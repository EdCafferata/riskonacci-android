package info.cafferata.riskonacci.networking.firebase

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Source
import info.cafferata.riskonacci.model.Deck
import info.cafferata.riskonacci.networking.ConnectFailure
import info.cafferata.riskonacci.networking.SessionMessage
import info.cafferata.riskonacci.networking.SessionTransport
import info.cafferata.riskonacci.viewmodel.VoteState
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Multiplayer transport backed by Firebase — the same Firestore schema
 * as the iOS app's `FirebaseSessionTransport.swift`, so a room works
 * across platforms. "Nearby" vs "Online" is purely a UI label here, not
 * a different transport: one shared backend works for local and remote
 * play alike.
 *
 * Real-time Firestore listeners push state changes to every device
 * immediately. A lightweight heartbeat still runs periodically, but only
 * to broadcast "I'm still here" (`lastSeen`/`hostHeartbeatAt`), not to
 * fetch anything.
 *
 * The room's creator is host for as long as they are present. While they
 * are away, it's the lexicographically smallest participant ID among the
 * active roster. Every device computes this independently ([hostId]), and
 * the iOS app must use exactly the same rule. Firestore's security rules
 * (see the repo README) let *any* current participant write the room
 * document, so taking over needs no handoff.
 */
class FirebaseSessionTransport : SessionTransport {
    companion object {
        private const val HEARTBEAT_INTERVAL_MS = 5_000L
        private const val STALE_THRESHOLD_MS = 15_000L
    }

    override var localParticipantId: String = ""
        private set
    private var localNickname = ""
    private var roomId = ""

    private val db = FirebaseFirestore.getInstance()
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var roomListener: ListenerRegistration? = null
    private var participantsListener: ListenerRegistration? = null
    private var votesListener: ListenerRegistration? = null
    private var heartbeatJob: Job? = null

    private var hasReceivedInitialRoster = false
    private var hasSignaledConnected = false
    private val activeParticipants = mutableMapOf<String, Date>()
    private var creatorId: String? = null
    private var publishedHostId: String? = null
    private var knownDeckRaw: String? = null
    private var knownTwoRoundsEnabled: Boolean? = null
    private var knownEpoch: Int? = null
    private var knownIsRevealed: Boolean? = null
    private var latestVotes: List<FirebaseVoteDocument> = emptyList()
    private var isStopped = false

    override var onReceive: ((SessionMessage, String) -> Unit)? = null
    override var onPeerConnected: ((String, String) -> Unit)? = null
    override var onPeerDisconnected: ((String) -> Unit)? = null
    override var onLocalParticipantReady: ((String) -> Unit)? = null
    override var onConnected: (() -> Unit)? = null
    override var onConnectFailed: ((ConnectFailure) -> Unit)? = null
    override var onVotesChanged: ((Map<String, VoteState>) -> Unit)? = null
    override var onHostChanged: ((String) -> Unit)? = null

    /** Null until both the roster and the room have arrived, so a just-joined
     * device doesn't briefly conclude it's host because it sees only itself
     * or doesn't know the creator yet. */
    private val hostId: String?
        get() = when {
            !hasReceivedInitialRoster || knownEpoch == null -> null
            creatorId in activeParticipants -> creatorId
            else -> activeParticipants.keys.minOrNull()
        }

    private val computedLocalIsHost: Boolean get() = hostId == localParticipantId

    private val roomRef: DocumentReference get() = db.collection(FirebaseRoomDocument.COLLECTION).document(roomId)

    private val ownParticipantRef: DocumentReference
        get() = roomRef.collection(FirebaseParticipantDocument.COLLECTION).document(localParticipantId)

    override fun startHosting(roomId: String, nickname: String) {
        this.roomId = roomId
        localNickname = nickname
        scope.launch {
            if (!ensureSignedIn()) return@launch
            val room = FirebaseRoomDocument(hostId = localParticipantId, creatorId = localParticipantId, deckRaw = Deck.RISK.rawValue, twoRoundsEnabled = true)
            if (runCatching { roomRef.set(room).await() }.isFailure) return@launch fail(ConnectFailure.NO_CONNECTION)
            enterRoom()
        }
    }

    override fun join(roomId: String, nickname: String) {
        this.roomId = roomId
        localNickname = nickname
        scope.launch {
            if (!ensureSignedIn()) return@launch
            // SERVER: a cached copy says nothing about whether the room exists.
            val room = runCatching { roomRef.get(Source.SERVER).await() }.getOrNull()
                ?: return@launch fail(ConnectFailure.NO_CONNECTION)
            if (!room.exists()) return@launch fail(ConnectFailure.ROOM_NOT_FOUND)
            enterRoom()
        }
    }

    /** The participant document has to be on the server before listening:
     * the security rules only let a participant write the room. */
    private suspend fun enterRoom() {
        if (isStopped) return
        activeParticipants[localParticipantId] = Date()
        val doc = FirebaseParticipantDocument(nickname = localNickname)
        if (runCatching { ownParticipantRef.set(doc).await() }.isFailure) return fail(ConnectFailure.NO_CONNECTION)
        if (isStopped) return
        startListening()
        startHeartbeat()
    }

    private fun fail(failure: ConnectFailure) {
        if (!isStopped) onConnectFailed?.invoke(failure)
    }

    override fun stop() {
        isStopped = true
        roomListener?.remove()
        participantsListener?.remove()
        votesListener?.remove()
        heartbeatJob?.cancel()
        roomListener = null
        participantsListener = null
        votesListener = null
        heartbeatJob = null

        activeParticipants.clear()
        hasReceivedInitialRoster = false
        // Not signed in yet: nothing was written, and an empty document id is invalid.
        if (localParticipantId.isEmpty()) return

        val capturedRoomRef = roomRef
        val participantId = localParticipantId
        scope.launch {
            runCatching { capturedRoomRef.collection(FirebaseParticipantDocument.COLLECTION).document(participantId).delete().await() }
            for (key in FirebaseVoteDocument.RoundKey.entries) {
                runCatching {
                    capturedRoomRef.collection(FirebaseVoteDocument.COLLECTION)
                        .document(FirebaseVoteDocument.documentId(participantId, key))
                        .delete()
                        .await()
                }
            }
        }
    }

    // MARK: Auth

    /** Returns true once the local participant id is known. On failure
     * (no network) it fires [onConnectFailed] and returns false so the
     * caller bails out instead of writing documents with an empty id. */
    private suspend fun ensureSignedIn(): Boolean {
        val uid = FirebaseAuth.getInstance().currentUser?.uid
            ?: runCatching { FirebaseAuth.getInstance().signInAnonymously().await() }.getOrNull()?.user?.uid
        if (uid.isNullOrEmpty()) {
            fail(ConnectFailure.NO_CONNECTION)
            return false
        }
        localParticipantId = uid
        if (isStopped) return false
        onLocalParticipantReady?.invoke(uid)
        return true
    }

    // MARK: Sending

    override fun send(message: SessionMessage) {
        if (localParticipantId.isEmpty()) return
        when (message) {
            is SessionMessage.Hello, is SessionMessage.Roster -> Unit // identity/roster travel via Participant documents

            is SessionMessage.DeckChanged -> updateRoom("deckRaw" to message.deck.rawValue)

            is SessionMessage.SettingsChanged -> updateRoom("twoRoundsEnabled" to message.twoRoundsEnabled)

            is SessionMessage.Reset -> updateRoom("epoch" to FieldValue.increment(1), "isRevealed" to false)

            is SessionMessage.Reveal -> updateRoom("isRevealed" to true)

            is SessionMessage.Vote -> {
                if (message.participantId != localParticipantId) return
                val epoch = knownEpoch ?: return
                val roundKey = FirebaseVoteDocument.RoundKey.from(message.round)
                voteRef(message.participantId, roundKey).set(
                    FirebaseVoteDocument(participantId = message.participantId, roundKey = roundKey.wireValue, cardLabel = message.cardLabel, epoch = epoch),
                )
            }

            is SessionMessage.ClearVote -> {
                if (message.participantId != localParticipantId) return
                for (key in FirebaseVoteDocument.RoundKey.entries) voteRef(message.participantId, key).delete()
            }

            is SessionMessage.ClearRoundVote -> {
                if (message.participantId != localParticipantId) return
                voteRef(message.participantId, FirebaseVoteDocument.RoundKey.from(message.round)).delete()
            }
        }
    }

    /** Writes only the given fields. Rewriting the whole document would let
     * a heartbeat or a second change undo a reveal or reset made meanwhile.
     * Only the host writes; a failed write is dropped rather than fatal. */
    private fun updateRoom(vararg fields: Pair<String, Any>) {
        if (!computedLocalIsHost) return
        roomRef.update(mapOf(*fields, "hostID" to localParticipantId, "hostHeartbeatAt" to Date()))
    }

    private fun voteRef(participantId: String, roundKey: FirebaseVoteDocument.RoundKey): DocumentReference =
        roomRef.collection(FirebaseVoteDocument.COLLECTION).document(FirebaseVoteDocument.documentId(participantId, roundKey))

    // MARK: Real-time listeners

    private fun startListening() {
        roomListener = roomRef.addSnapshotListener { snapshot, _ ->
            val room = snapshot?.toObject(FirebaseRoomDocument::class.java) ?: return@addSnapshotListener
            handleRoomUpdate(room)
        }

        participantsListener = roomRef.collection(FirebaseParticipantDocument.COLLECTION)
            .addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, _ ->
                if (snapshot == null) return@addSnapshotListener
                val seen = mutableMapOf<String, Pair<Date, String>>()
                for (doc in snapshot.documents) {
                    val participant = doc.toObject(FirebaseParticipantDocument::class.java) ?: continue
                    seen[doc.id] = participant.lastSeen to participant.nickname
                }
                handleParticipantsUpdate(seen, isFromServer = !snapshot.metadata.isFromCache)
            }

        votesListener = roomRef.collection(FirebaseVoteDocument.COLLECTION)
            .addSnapshotListener { snapshot, _ ->
                if (snapshot == null) return@addSnapshotListener
                val votes = snapshot.documents.mapNotNull { it.toObject(FirebaseVoteDocument::class.java) }
                handleVotesUpdate(votes)
            }
    }

    private fun handleRoomUpdate(room: FirebaseRoomDocument) {
        if (isStopped) return
        // Older app versions rewrite the room without this field: keep what we know.
        creatorId = room.creatorId ?: creatorId
        if (knownDeckRaw != room.deckRaw) {
            knownDeckRaw = room.deckRaw
            Deck.fromRawValue(room.deckRaw)?.let { onReceive?.invoke(SessionMessage.DeckChanged(it), room.hostId) }
        }
        if (knownTwoRoundsEnabled != room.twoRoundsEnabled) {
            knownTwoRoundsEnabled = room.twoRoundsEnabled
            onReceive?.invoke(SessionMessage.SettingsChanged(room.twoRoundsEnabled), room.hostId)
        }
        val isNewRound = knownEpoch != null && knownEpoch != room.epoch
        if (isNewRound) {
            onReceive?.invoke(SessionMessage.Reset, room.hostId)
        }
        knownEpoch = room.epoch
        publishVotes()
        if (isNewRound || knownIsRevealed != room.isRevealed) {
            knownIsRevealed = room.isRevealed
            if (room.isRevealed) {
                onReceive?.invoke(SessionMessage.Reveal, room.hostId)
            }
        }
        publishHost()
        signalConnectedIfReady()
    }

    private fun handleParticipantsUpdate(seen: Map<String, Pair<Date, String>>, isFromServer: Boolean) {
        if (isStopped) return
        // The cache may hold only our own document; electing a host from
        // that would make every newcomer host for a moment.
        if (!hasReceivedInitialRoster && !isFromServer) return
        hasReceivedInitialRoster = true
        val now = Date()
        val fresh = seen.filterValues { now.time - it.first.time < STALE_THRESHOLD_MS }

        for ((id, value) in fresh) {
            if (!activeParticipants.containsKey(id)) {
                activeParticipants[id] = value.first
                if (id != localParticipantId) {
                    onPeerConnected?.invoke(id, value.second)
                }
            }
        }
        for (id in activeParticipants.keys.toList()) {
            if (!fresh.containsKey(id)) {
                activeParticipants.remove(id)
                if (id != localParticipantId) {
                    onPeerDisconnected?.invoke(id)
                }
            }
        }
        for ((id, value) in fresh) {
            activeParticipants[id] = value.first
        }
        publishVotes()
        publishHost()
        signalConnectedIfReady()
    }

    private fun publishHost() {
        val id = hostId
        if (id == null || id == publishedHostId) return
        publishedHostId = id
        onHostChanged?.invoke(id)
    }

    /** Needs both: without the roster there is no host, without the room's
     * epoch a vote can't be sent. */
    private fun signalConnectedIfReady() {
        if (hasSignaledConnected || !hasReceivedInitialRoster || knownEpoch == null) return
        hasSignaledConnected = true
        onConnected?.invoke()
    }

    private fun handleVotesUpdate(votes: List<FirebaseVoteDocument>) {
        latestVotes = votes
        publishVotes()
    }

    /** Votes, room and roster arrive in any order, so this runs after each
     * of them and always reports the full picture. */
    private fun publishVotes() {
        val epoch = knownEpoch
        if (isStopped || epoch == null) return
        val states = mutableMapOf<String, VoteState>()
        for (vote in latestVotes) {
            if (vote.epoch != epoch || vote.participantId == localParticipantId) continue
            if (!activeParticipants.containsKey(vote.participantId)) continue
            val roundKey = FirebaseVoteDocument.RoundKey.entries.firstOrNull { it.wireValue == vote.roundKey } ?: continue
            states[vote.participantId] = (states[vote.participantId] ?: VoteState()).with(roundKey.round, vote.cardLabel)
        }
        onVotesChanged?.invoke(states)
    }

    // MARK: Heartbeat

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (true) {
                sendHeartbeat()
                delay(HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    private fun sendHeartbeat() {
        ownParticipantRef.set(FirebaseParticipantDocument(nickname = localNickname))
        if (computedLocalIsHost) {
            updateRoom() // always stamps hostID/hostHeartbeatAt
        }
    }
}

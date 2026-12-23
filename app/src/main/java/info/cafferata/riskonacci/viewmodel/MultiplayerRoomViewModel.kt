package info.cafferata.riskonacci.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import info.cafferata.riskonacci.model.Deck
import info.cafferata.riskonacci.model.PokerCard
import info.cafferata.riskonacci.model.RiskAxis
import info.cafferata.riskonacci.model.RiskRound
import info.cafferata.riskonacci.networking.ConnectFailure
import info.cafferata.riskonacci.networking.RoomId
import info.cafferata.riskonacci.networking.SessionMessage
import info.cafferata.riskonacci.networking.SessionParticipant
import info.cafferata.riskonacci.networking.SessionTransport
import info.cafferata.riskonacci.networking.firebase.FirebaseSessionTransport

/** Likelihood and Impact are tracked separately — a participant's Impact
 * pick must not overwrite their Likelihood pick, since the combined
 * reveal needs both at once. */
data class VoteState(
    val likelihoodLabel: String? = null,
    val impactLabel: String? = null,
    val singleLabel: String? = null,
) {
    /** A copy, never a change in place: Compose only redraws for a new value. */
    fun with(round: RiskRound?, label: String?): VoteState = when (round) {
        RiskRound.LIKELIHOOD -> copy(likelihoodLabel = label)
        RiskRound.IMPACT -> copy(impactLabel = label)
        null -> copy(singleLabel = label)
    }

    val hasVoted: Boolean get() = singleLabel != null || likelihoodLabel != null || impactLabel != null
}

enum class ConnectionState { IDLE, CONNECTING, CONNECTED, FAILED }

/**
 * Room state for a live multiplayer session, backed by Firebase — same
 * schema as the iOS app's `MultiplayerRoomViewModel.swift`, so a room
 * works across platforms. "Host" isn't a role assigned at connect time,
 * it's whoever currently has the lexicographically smallest participant
 * ID among everyone still present, recomputed independently by each
 * device from its own view of the participant list.
 */
class MultiplayerRoomViewModel : ViewModel() {
    var roomId by mutableStateOf("")
        private set
    val participants = mutableStateListOf<SessionParticipant>()
    var selectedDeck by mutableStateOf(Deck.RISK)
        private set
    var twoRoundsEnabled by mutableStateOf(true)
    val votes = mutableStateMapOf<String, VoteState>()
    var isRevealed by mutableStateOf(false)
        private set
    var connectionState by mutableStateOf(ConnectionState.IDLE)
        private set
    var connectFailure by mutableStateOf(ConnectFailure.NO_CONNECTION)
        private set

    private var transport: SessionTransport? = null
    private var localNickname = ""
    private var connectTimeoutJob: Job? = null

    companion object {
        /** How long to wait for the backend to confirm the room is live
         * before giving up and showing a clear "couldn't connect" screen,
         * rather than leaving the user staring at an empty room. */
        private const val CONNECT_TIMEOUT_MS = 15_000L
    }

    /** Null until sign-in has completed. */
    var localParticipantId by mutableStateOf<String?>(null)
        private set

    /** Lexicographically smallest participant ID currently connected —
     * the same rule evaluated independently on every device, so they
     * always agree without needing to coordinate. */
    val hostId: String? get() = participants.map { it.id }.minOrNull()

    val isHost: Boolean
        get() = connectionState == ConnectionState.CONNECTED && hostId != null && hostId == localParticipantId

    val isTwoRoundFlow: Boolean get() = selectedDeck == Deck.RISK && twoRoundsEnabled

    fun hostRoom(nickname: String) {
        localNickname = nickname
        roomId = RoomId.generate()
        startConnecting { it.startHosting(roomId, nickname) }
    }

    fun joinRoom(roomId: String, nickname: String) {
        localNickname = nickname
        this.roomId = roomId
        startConnecting { it.join(roomId, nickname) }
    }

    /** Shared host/join setup: wire a fresh transport, kick off the
     * connection, and arm a timeout. The local participant is added later
     * via [handleLocalParticipantReady] once sign-in resolves its real id. */
    private fun startConnecting(begin: (SessionTransport) -> Unit) {
        leave()
        connectionState = ConnectionState.CONNECTING

        val newTransport = FirebaseSessionTransport()
        wire(newTransport)
        transport = newTransport
        begin(newTransport)

        connectTimeoutJob = viewModelScope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (connectionState == ConnectionState.CONNECTING) handleConnectFailed(ConnectFailure.NO_CONNECTION)
        }
    }

    fun leave() {
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        transport?.stop()
        transport = null
        localParticipantId = null
        participants.clear()
        votes.clear()
        isRevealed = false
        connectionState = ConnectionState.IDLE
    }

    // Host-only actions — enforced by the `isHost` guard, not by only the
    // host being able to reach the network: anyone could technically
    // send these, they just won't take effect locally unless the
    // election agrees they're host, and Firestore's security rules only
    // let a current participant write the shared room document at all.

    fun selectDeck(deck: Deck) {
        if (!isHost) return
        selectedDeck = deck
        resetRound()
        transport?.send(SessionMessage.DeckChanged(deck))
    }

    fun updateTwoRoundsEnabled(enabled: Boolean) {
        if (!isHost) return
        twoRoundsEnabled = enabled
        resetRound()
        transport?.send(SessionMessage.SettingsChanged(enabled))
    }

    fun resetRound() {
        if (!isHost) return
        votes.clear()
        isRevealed = false
        transport?.send(SessionMessage.Reset)
    }

    fun reveal() {
        if (!isHost) return
        isRevealed = true
        transport?.send(SessionMessage.Reveal)
    }

    // Voting (any participant)

    /** The round the local player is on. Stays on Impact once both are done,
     * so the cards shown and the vote being changed are always the same round. */
    val localRound: RiskRound
        get() = if (votes[localParticipantId]?.likelihoodLabel == null) RiskRound.LIKELIHOOD else RiskRound.IMPACT

    /** The cards the local player can pick from right now. */
    val localCards: List<PokerCard>
        get() = when {
            !isTwoRoundFlow -> selectedDeck.cards
            localRound == RiskRound.LIKELIHOOD -> RiskAxis.LIKELIHOOD.cards
            else -> RiskAxis.IMPACT.cards
        }

    fun pick(card: PokerCard) {
        val localId = localParticipantId ?: return
        // The second check drops a late tap on a card from the previous round.
        if (connectionState != ConnectionState.CONNECTED || localCards.none { it.label == card.label }) return
        val round = if (isTwoRoundFlow) localRound else null
        votes[localId] = (votes[localId] ?: VoteState()).with(round, card.label)
        transport?.send(SessionMessage.Vote(localId, round, card.label))
    }

    fun hasVoted(participantId: String): Boolean = votes[participantId]?.hasVoted ?: false

    /** True once the local player has voted at least once in the current
     * two-round flow, i.e. there's something to step back to. */
    val canGoBack: Boolean
        get() {
            val localId = localParticipantId ?: return false
            return isTwoRoundFlow && votes[localId]?.likelihoodLabel != null
        }

    /** Steps back one round (Impact -> Likelihood) so the answer can be
     * changed, without discarding the other round's already-cast vote. */
    fun goBack() {
        val localId = localParticipantId ?: return
        val state = votes[localId] ?: return
        val round = when {
            state.impactLabel != null -> RiskRound.IMPACT
            state.likelihoodLabel != null -> RiskRound.LIKELIHOOD
            else -> return
        }
        votes[localId] = state.with(round, null)
        transport?.send(SessionMessage.ClearRoundVote(localId, round))
    }

    // Wiring

    private fun wire(transport: SessionTransport) {
        transport.onPeerConnected = { id, nickname -> handlePeerConnected(id, nickname) }
        transport.onPeerDisconnected = { id -> handlePeerDisconnected(id) }
        transport.onReceive = { message, senderId -> handle(message, senderId) }
        transport.onLocalParticipantReady = { id -> handleLocalParticipantReady(id) }
        transport.onConnected = { handleConnected() }
        transport.onConnectFailed = { failure -> handleConnectFailed(failure) }
        transport.onVotesChanged = { others -> handleVotesChanged(others) }
    }

    /** Sign-in resolved our real id — add ourselves to the roster now
     * (the placeholder couldn't be added earlier because the id was
     * still empty). */
    private fun handleLocalParticipantReady(id: String) {
        localParticipantId = id
        if (participants.none { it.id == id }) {
            participants.add(SessionParticipant(id, localNickname))
        }
    }

    private fun handleConnected() {
        connectTimeoutJob?.cancel()
        connectTimeoutJob = null
        connectionState = ConnectionState.CONNECTED
    }

    private fun handleConnectFailed(failure: ConnectFailure) {
        leave()
        connectFailure = failure
        connectionState = ConnectionState.FAILED
    }

    private fun handleVotesChanged(others: Map<String, VoteState>) {
        votes.keys.toList().filter { it != localParticipantId && it !in others }.forEach { votes.remove(it) }
        votes.putAll(others)
    }

    private fun handlePeerConnected(id: String, nickname: String) {
        if (participants.none { it.id == id }) {
            participants.add(SessionParticipant(id, nickname))
        }
    }

    private fun handlePeerDisconnected(id: String) {
        participants.removeAll { it.id == id }
        votes.remove(id)
    }

    private fun handle(message: SessionMessage, senderId: String) {
        when (message) {
            is SessionMessage.Hello, is SessionMessage.Roster, is SessionMessage.Vote,
            is SessionMessage.ClearVote, is SessionMessage.ClearRoundVote,
            -> Unit // arrive as documents, see onPeerConnected/onVotesChanged

            is SessionMessage.DeckChanged -> selectedDeck = message.deck

            is SessionMessage.SettingsChanged -> twoRoundsEnabled = message.twoRoundsEnabled

            SessionMessage.Reset -> {
                votes.clear()
                isRevealed = false
            }

            SessionMessage.Reveal -> isRevealed = true
        }
    }
}

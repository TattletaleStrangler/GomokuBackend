package com.oldmermaidman.gomoku.backend.game;

import com.oldmermaidman.gomoku.backend.game.domain.GameStatus;
import com.oldmermaidman.gomoku.backend.game.domain.Visibility;
import com.oldmermaidman.gomoku.backend.testsupport.GameTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A rematch of a finished game (FEATURES.md).
 *
 * <p>A rematch is a proposal with an answer, exactly like a draw: the offerer opens a
 * private room with the colours swapped, the opponent decides within ten seconds, and a
 * refusal or a timeout costs the offerer one of three attempts. Taking the offer back is
 * free, and calling {@code /rematch} while the opponent's offer waits is the consent to
 * it, so the tap on a single button works both ways.
 */
class GameRematchTest extends GameTestSupport {

    /** Named apart from the inherited {@code games} service, which the tests also use. */
    @Autowired
    private GameRepository gameRepository;

    @BeforeEach
    void cleanPublicRooms() {
        gameRepository.deleteAll(gameRepository.findByStatus(GameStatus.WAITING).stream()
                .filter(room -> room.getVisibility() == Visibility.PUBLIC)
                .toList());
    }

    @Test
    void theOfferWaitsAndTheOpponentAgreesByDeciding() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(bob, gameId, "resign");

        Response offer = rematch(alice, gameId);

        assertThat(offer.status()).isEqualTo(200);
        // The answer is the finished game: the new room is offered, not entered.
        assertThat(offer.text("$.status")).isEqualTo("FINISHED");
        assertThat(offer.text("$.rematchRequestedBy")).isEqualTo("BLACK");
        assertThat(offer.has("$.rematchDeadline")).isTrue();
        assertThat(offer.number("$.rematchRemaining")).isEqualTo(3);
        String roomId = offer.text("$.rematchGameId");
        assertThat(roomId).isNotEqualTo(gameId);
        assertThat(roomEntity(roomId).getStatus()).isEqualTo(GameStatus.WAITING);
        // Both players see the same offer on the finished game.
        assertThat(snapshot(bob, gameId).text("$.rematchRequestedBy")).isEqualTo("BLACK");

        Response accepted = rematchDecision(bob, gameId, true);

        assertThat(accepted.text("$.status")).isEqualTo("ACTIVE");
        assertThat(accepted.text("$.gameId")).isEqualTo(roomId);
        // Colours swap: Alice played black, so the rematch gives her white and Bob black.
        assertThat(accepted.text("$.you")).isEqualTo("BLACK");
        assertThat(accepted.text("$.black.nickname")).isEqualTo(bob.nickname());
        assertThat(accepted.text("$.white.nickname")).isEqualTo(alice.nickname());
        assertThat(accepted.text("$.turn")).isEqualTo("BLACK");
        assertThat(snapshot(alice, roomId).text("$.you")).isEqualTo("WHITE");
        // The offer no longer hangs on the finished game.
        assertThat(snapshot(alice, gameId).has("$.rematchRequestedBy")).isFalse();
    }

    @Test
    void askingAgainWhileTheOfferStandsOpensNoSecondRoom() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(alice, gameId, "resign");

        Response first = rematch(bob, gameId);
        String roomId = first.text("$.rematchGameId");

        Response again = rematch(bob, gameId);

        assertThat(again.status()).isEqualTo(200);
        assertThat(again.text("$.gameId")).isEqualTo(gameId);
        assertThat(again.text("$.rematchGameId")).isEqualTo(roomId);
        assertThat(again.text("$.rematchRequestedBy")).isEqualTo("WHITE");
        // Neither a second room nor a spent attempt.
        assertThat(again.number("$.rematchRemaining")).isEqualTo(3);
        assertThat(roomEntity(roomId).getStatus()).isEqualTo(GameStatus.WAITING);
    }

    @Test
    void pressingRematchOnTheOpponentsOfferIsConsent() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(bob, gameId, "resign");

        rematch(alice, gameId);
        Response accepted = rematch(bob, gameId);

        assertThat(accepted.text("$.status")).isEqualTo("ACTIVE");
        assertThat(accepted.text("$.you")).isEqualTo("BLACK");
        assertThat(accepted.text("$.black.nickname")).isEqualTo(bob.nickname());
        assertThat(accepted.text("$.white.nickname")).isEqualTo(alice.nickname());
    }

    @Test
    void aRefusalSpendsTheOfferersAttemptAndTheOfferMayBeMadeAgain() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(bob, gameId, "resign");
        String roomId = rematch(alice, gameId).text("$.rematchGameId");

        Response refused = rematchDecision(bob, gameId, false);

        assertThat(refused.status()).isEqualTo(200);
        assertThat(refused.text("$.status")).isEqualTo("FINISHED");
        assertThat(refused.has("$.rematchRequestedBy")).isFalse();
        // The attempt belongs to the offerer; the player who answered keeps their own.
        assertThat(refused.number("$.rematchRemaining")).isEqualTo(3);
        assertThat(snapshot(alice, gameId).number("$.rematchRemaining")).isEqualTo(2);
        assertThat(roomEntity(roomId).getStatus()).isEqualTo(GameStatus.ABANDONED);

        // The offerer may try again, and a fresh room is opened for it.
        Response again = rematch(alice, gameId);
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.number("$.rematchRemaining")).isEqualTo(2);
        assertThat(again.text("$.rematchRequestedBy")).isEqualTo("BLACK");
        assertThat(again.text("$.rematchGameId")).isNotEqualTo(roomId);
        // Leave no pending offer behind: other tests share this database.
        assertThat(rematchCancel(alice, gameId).status()).isEqualTo(200);
    }

    @Test
    void anOfferNobodyAnswersExpiresAndSpendsTheAttempt() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(bob, gameId, "resign");
        String roomId = rematch(alice, gameId).text("$.rematchGameId");

        advanceClock(Duration.ofSeconds(11));
        int expired = games.expireRematchRequests();

        // Other games in the shared database may also have had an offer waiting.
        assertThat(expired).isGreaterThanOrEqualTo(1);
        Response view = snapshot(alice, gameId);
        assertThat(view.text("$.status")).isEqualTo("FINISHED");
        assertThat(view.has("$.rematchRequestedBy")).isFalse();
        assertThat(view.number("$.rematchRemaining")).isEqualTo(2);
        assertThat(roomEntity(roomId).getStatus()).isEqualTo(GameStatus.ABANDONED);
    }

    @Test
    void aLateAgreementCountsAsARefusal() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(bob, gameId, "resign");
        String roomId = rematch(alice, gameId).text("$.rematchGameId");

        advanceClock(Duration.ofSeconds(11));
        Response late = rematchDecision(bob, gameId, true);

        // The deadline belongs to the server: a late yes is a no.
        assertThat(late.text("$.status")).isEqualTo("FINISHED");
        assertThat(late.has("$.rematchRequestedBy")).isFalse();
        assertThat(snapshot(alice, gameId).number("$.rematchRemaining")).isEqualTo(2);
        assertThat(roomEntity(roomId).getStatus()).isEqualTo(GameStatus.ABANDONED);
    }

    @Test
    void withdrawingTheOfferSpendsNothingAndClosesTheRoom() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(bob, gameId, "resign");
        String roomId = rematch(alice, gameId).text("$.rematchGameId");
        GameEntity room = roomEntity(roomId);

        Response cancelled = rematchCancel(alice, gameId);

        assertThat(cancelled.status()).isEqualTo(200);
        assertThat(cancelled.text("$.status")).isEqualTo("FINISHED");
        assertThat(cancelled.has("$.rematchRequestedBy")).isFalse();
        // Taking one's own proposal back is free.
        assertThat(cancelled.number("$.rematchRemaining")).isEqualTo(3);
        assertThat(roomEntity(roomId).getStatus()).isEqualTo(GameStatus.ABANDONED);
        // The closed room can no longer be entered, even by the player it was opened for.
        Response join = joinGame(bob, room.getCode());
        assertThat(join.status()).isEqualTo(409);
        assertThat(join.text("$.code")).isEqualTo("ROOM_FULL");
    }

    @Test
    void theLimitIsThreeOffersPerPlayer() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(bob, gameId, "resign");

        for (int i = 0; i < 3; i++) {
            assertThat(rematch(alice, gameId).status()).isEqualTo(200);
            assertThat(rematchDecision(bob, gameId, false).status()).isEqualTo(200);
        }

        Response refused = rematch(alice, gameId);
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.text("$.code")).isEqualTo("REMATCH_LIMIT_REACHED");
        // The attempts are per player: the opponent still has all three.
        assertThat(snapshot(alice, gameId).number("$.rematchRemaining")).isZero();
        assertThat(snapshot(bob, gameId).number("$.rematchRemaining")).isEqualTo(3);
    }

    @Test
    void onlyTheOpponentAnswersAndOnlyTheOffererWithdraws() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(alice, gameId, "resign");

        // Nothing is pending yet.
        assertThat(conflict(rematchDecision(bob, gameId, true))).isEqualTo("REMATCH_NOT_REQUESTED");
        assertThat(conflict(rematchCancel(bob, gameId))).isEqualTo("REMATCH_NOT_REQUESTED");

        rematch(bob, gameId);

        // The offerer cannot answer their own offer, and somebody else cannot
        // withdraw it.
        assertThat(conflict(rematchDecision(bob, gameId, true))).isEqualTo("REMATCH_NOT_REQUESTED");
        assertThat(conflict(rematchCancel(alice, gameId))).isEqualTo("REMATCH_NOT_REQUESTED");
        // ... and the offer still stands.
        assertThat(snapshot(bob, gameId).text("$.rematchRequestedBy")).isEqualTo("WHITE");

        // Leave no pending offer behind: other tests share this database.
        assertThat(rematchCancel(bob, gameId).status()).isEqualTo(200);
    }

    @Test
    void aRunningGameCannotBeRematched() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");

        Response refused = rematch(alice, gameId);

        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.text("$.code")).isEqualTo("REMATCH_NOT_ALLOWED");
    }

    @Test
    void onlyThePlayersMayRematch() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        Player carol = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(alice, gameId, "resign");

        assertThat(rematch(carol, gameId).status()).isEqualTo(403);
        assertThat(rematchDecision(carol, gameId, true).status()).isEqualTo(403);
        assertThat(rematchCancel(carol, gameId).status()).isEqualTo(403);
    }

    @Test
    void aRankedGameKeepsTheRematchRankedAndACasualOneStaysCasual() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String casual = openGame(alice, bob, "UNTIMED");
        action(alice, casual, "resign");

        assertThat(roomEntity(rematch(bob, casual).text("$.rematchGameId")).isRanked()).isFalse();

        Player carol = newPlayer();
        Player dave = newPlayer();
        quickMatch(carol, "FREESTYLE", "RAPID");
        Response ranked = quickMatch(dave, "FREESTYLE", "RAPID");
        String rankedId = ranked.text("$.gameId");
        action(dave, rankedId, "resign");

        assertThat(roomEntity(rematch(carol, rankedId).text("$.rematchGameId")).isRanked()).isTrue();
    }

    @Test
    void aRematchGameCanBeRematchedInItsTurn() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(bob, gameId, "resign");
        rematch(alice, gameId);
        String rematchId = rematchDecision(bob, gameId, true).text("$.gameId");

        // Bob plays black in the first rematch; losing it, he offers the next one.
        action(bob, rematchId, "resign");
        Response offer = rematch(bob, rematchId);

        assertThat(offer.text("$.status")).isEqualTo("FINISHED");
        assertThat(offer.text("$.rematchRequestedBy")).isEqualTo("BLACK");

        Response accepted = rematchDecision(alice, rematchId, true);

        assertThat(accepted.text("$.status")).isEqualTo("ACTIVE");
        assertThat(accepted.text("$.gameId")).isNotEqualTo(rematchId);
        // The colours swap again: Alice, white in the first rematch, takes black.
        assertThat(accepted.text("$.you")).isEqualTo("BLACK");
        assertThat(accepted.text("$.black.nickname")).isEqualTo(alice.nickname());
        assertThat(accepted.text("$.white.nickname")).isEqualTo(bob.nickname());
    }

    @Test
    void aRematchRoomIsPrivateAndNotInTheLobby() throws Exception {
        Player alice = newPlayer();
        Player bob = newPlayer();
        String gameId = openGame(alice, bob, "UNTIMED");
        action(alice, gameId, "resign");

        rematch(bob, gameId);

        assertThat(lobby(alice).number("$.length()")).isZero();
    }

    /** The error code of a call the game refused as a conflict. */
    private static String conflict(Response response) {
        assertThat(response.status()).isEqualTo(409);
        return response.text("$.code");
    }

    private GameEntity roomEntity(String roomId) {
        return gameRepository.findById(UUID.fromString(roomId)).orElseThrow();
    }
}

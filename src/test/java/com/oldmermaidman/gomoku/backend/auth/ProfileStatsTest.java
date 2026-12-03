package com.oldmermaidman.gomoku.backend.auth;

import com.oldmermaidman.gomoku.backend.game.GameRepository;
import com.oldmermaidman.gomoku.backend.game.domain.GameStatus;
import com.oldmermaidman.gomoku.backend.game.domain.Visibility;
import com.oldmermaidman.gomoku.backend.testsupport.GameTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The record on the profile (owner's rule, 0.20.0): it sits next to the rating, so it
 * counts <b>ranked</b> games only. A friendly room by code settles no rating and must
 * settle no record — a player who beats a friend in a private room still shows the
 * same wins as before.
 */
class ProfileStatsTest extends GameTestSupport {

    @Autowired
    private GameRepository repository;

    /** Quick match pairs with the oldest waiting public room: start clean. */
    @BeforeEach
    void cleanPublicRooms() {
        repository.deleteAll(repository.findByStatus(GameStatus.WAITING).stream()
                .filter(room -> room.getVisibility() == Visibility.PUBLIC)
                .toList());
    }

    @Test
    void theProfileCountsRankedGamesOnly() throws Exception {
        Player winner = newPlayer();
        Player loser = newPlayer();

        // Ranked: quick match pairs them, the guest took black, black resigns.
        quickMatch(winner, "FREESTYLE", "RAPID");
        Response matched = quickMatch(loser, "FREESTYLE", "RAPID");
        assertThat(matched.text("$.status")).isEqualTo("ACTIVE");
        action(loser, matched.text("$.gameId"), "resign");

        // Friendly: the same winner takes a room-by-code game too (creator resigned).
        Player friend = newPlayer();
        String friendly = openGame(friend, winner, "UNTIMED");
        action(friend, friendly, "resign");

        Response me = get("/api/v1/me", winner.token());
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.number("$.stats.wins")).as("only the ranked win counts").isEqualTo(1);
        assertThat(me.number("$.stats.losses")).isZero();
        assertThat(me.number("$.stats.draws")).isZero();

        Response beaten = get("/api/v1/me", loser.token());
        assertThat(beaten.number("$.stats.losses")).isEqualTo(1);
        assertThat(beaten.number("$.stats.wins")).isZero();
    }
}
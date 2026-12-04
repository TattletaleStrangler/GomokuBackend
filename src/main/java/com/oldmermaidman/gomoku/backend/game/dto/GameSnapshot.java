package com.oldmermaidman.gomoku.backend.game.dto;

import com.oldmermaidman.gomoku.backend.game.domain.Stone;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The whole state of a game, as every game endpoint returns it
 * (TZ_BACKEND.md §7).
 *
 * <p>{@code you} is the caller's colour, {@code turn} is null when nobody is to move,
 * and the clock values are already the live ones at {@code serverTime}: the client
 * counts down from them instead of trusting the device clock.
 */
public record GameSnapshot(
        UUID gameId,
        String code,
        String rule,
        String timeControl,
        String status,
        /** True for quick-play games, whose result settles the Elo rating. */
        boolean ranked,
        PlayerView black,
        PlayerView white,
        String you,
        int ply,
        String turn,
        List<MoveView> moves,
        ClockView clocks,
        Instant serverTime,
        String result,
        String finishReason,
        /** How many undo requests the viewer still has in this game. */
        int undoRemaining,
        /** The pending undo request, or null when none is pending. */
        UndoView undo,
        /**
         * The stone an accepted undo removed, shown as a ghost only to the player who
         * asked; null for the opponent and when nothing was taken back.
         */
        MoveView lastUndoneMove,
        /**
         * The room offered for a rematch of this finished game, or null. Both players
         * see it; the room's own snapshot says whether they are in it already.
         */
        UUID rematchGameId,
        /**
         * Who offered the pending rematch, as a colour; null when no offer is pending.
         * Both players read it: the opponent answers it, the offerer waits for it.
         */
        Stone rematchRequestedBy,
        /** Until when the opponent must answer the rematch offer; null when none waits. */
        Instant rematchDeadline,
        /** How many rematch offers the viewer still has in this game. */
        int rematchRemaining,
        /** How many draw offers the viewer still has in this game. */
        int drawRemaining,
        /** The pending draw offer, or null when none is pending. */
        DrawView draw) {

    /**
     * One player: {@code rating} is their current Elo, {@code ratingDelta} the change a
     * just-finished ranked game produced (null in every other case), and {@code deleted}
     * says the account was anonymised — the nickname is then a {@code del_} placeholder
     * and must not be shown as a name (the client renders "deleted player" instead).
     */
    public record PlayerView(
            UUID userId,
            String nickname,
            Integer rating,
            Integer ratingDelta,
            boolean deleted) {
    }

    public record MoveView(int ply, int x, int y, String color) {
    }

    /** Milliseconds left; both null for a game without clocks. */
    public record ClockView(Long blackRemainingMs, Long whiteRemainingMs, String running) {
    }

    /**
     * A pending undo request: who asked (as a colour), until when the opponent must
     * answer (server time), and which move is at stake.
     */
    public record UndoView(String requestedBy, Instant deadline, int ply) {
    }

    /**
     * A pending draw offer: who asked (as a colour) and until when the opponent must
     * answer (server time). Unlike an undo, there is no move at stake.
     */
    public record DrawView(String requestedBy, Instant deadline) {
    }
}
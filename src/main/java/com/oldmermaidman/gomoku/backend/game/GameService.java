package com.oldmermaidman.gomoku.backend.game;

import com.oldmermaidman.gomoku.backend.common.ApiError;
import com.oldmermaidman.gomoku.backend.common.ApiException;
import com.oldmermaidman.gomoku.backend.game.domain.Board;
import com.oldmermaidman.gomoku.backend.game.domain.ClockCalculator;
import com.oldmermaidman.gomoku.backend.game.domain.ColorChoice;
import com.oldmermaidman.gomoku.backend.game.domain.EloRating;
import com.oldmermaidman.gomoku.backend.game.domain.FinishReason;
import com.oldmermaidman.gomoku.backend.game.domain.GameResult;
import com.oldmermaidman.gomoku.backend.game.domain.GameStatus;
import com.oldmermaidman.gomoku.backend.game.domain.Referee;
import com.oldmermaidman.gomoku.backend.game.domain.Rule;
import com.oldmermaidman.gomoku.backend.game.domain.Stone;
import com.oldmermaidman.gomoku.backend.game.domain.TimeControl;
import com.oldmermaidman.gomoku.backend.game.domain.Visibility;
import com.oldmermaidman.gomoku.backend.game.dto.GameHistoryView;
import com.oldmermaidman.gomoku.backend.game.dto.GameSnapshot;
import com.oldmermaidman.gomoku.backend.game.dto.LobbyGameView;
import com.oldmermaidman.gomoku.backend.config.GameProperties;
import com.oldmermaidman.gomoku.backend.moderation.BanRepository;
import com.oldmermaidman.gomoku.backend.user.User;
import com.oldmermaidman.gomoku.backend.user.UserRepository;
import com.oldmermaidman.gomoku.backend.ws.GameChanged;
import com.oldmermaidman.gomoku.backend.ws.GameEventType;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Rooms and games: the server is the only authority on what happens (TZ_BACKEND.md §10).
 *
 * <p>Every endpoint returns the full {@link GameSnapshot}, so a client never has to
 * patch its own copy: it replaces its state with what the server says. The referee
 * judges the position, the clocks are charged here, and a move that arrives with the
 * wrong move number is rejected instead of being guessed at.
 */
@Service
public class GameService {

    private static final Logger log = LoggerFactory.getLogger(GameService.class);

    /**
     * Four digits: the whole code fits in one short message and is easy to say, send and
     * type by hand. Ten thousand combinations look guessable, but joining is limited per
     * player ({@code RequestLimitFilter}), so a search takes longer than any waiting room
     * does; only open codes have to differ, and a collision is retried.
     */
    private static final String CODE_ALPHABET = "0123456789";
    private static final int CODE_LENGTH = 4;
    private static final int CODE_ATTEMPTS = 20;

    private static final List<GameStatus> OPEN = List.of(GameStatus.WAITING, GameStatus.ACTIVE);
    private static final List<GameStatus> STARTED =
            List.of(GameStatus.ACTIVE, GameStatus.FINISHED, GameStatus.ABANDONED);

    /** The lobby shows at most this many rooms; one player can only ever hold one. */
    private static final int LOBBY_LIMIT = 50;

    /** The history page size cap; the client asks for twenty by default. */
    private static final int HISTORY_LIMIT = 50;

    private final GameRepository games;
    private final MoveRepository moves;
    private final UserRepository users;
    private final Clock clock;
    private final GameProperties properties;
    private final ApplicationEventPublisher events;
    private final EntityManager entityManager;
    private final BanRepository bans;
    private final SecureRandom random = new SecureRandom();

    public GameService(
            GameRepository games,
            MoveRepository moves,
            UserRepository users,
            Clock clock,
            GameProperties properties,
            ApplicationEventPublisher events,
            EntityManager entityManager,
            BanRepository bans) {
        this.games = games;
        this.moves = moves;
        this.users = users;
        this.clock = clock;
        this.properties = properties;
        this.events = events;
        this.entityManager = entityManager;
        this.bans = bans;
    }

    // ---- rooms ------------------------------------------------------------

    @Transactional
    public GameSnapshot create(
            UUID userId,
            Rule rule,
            TimeControl timeControl,
            ColorChoice creatorColor,
            Visibility visibility) {
        Instant now = clock.instant();
        User creator = lockUser(userId);
        failIfPlaying(userId);

        // No choice means the creator takes black, the historical default; no
        // visibility means the room stays private to its code.
        ColorChoice color = creatorColor == null ? ColorChoice.BLACK : creatorColor;
        Visibility listed = visibility == null ? Visibility.PRIVATE : visibility;
        GameEntity game = GameEntity.waitingRoom(
                nextCode(), rule, timeControl, userId, color, listed, false, now);
        games.save(game);
        events.publishEvent(new GameChanged(game.getId(), GameEventType.GAME_STATE));
        // The by-code counterpart of the quick-match line. Without it a created room
        // shows up in the log only as a bare POST /api/v1/games, with no code, no
        // settings and no hint that quick match will never see this room.
        log.info("room: {} created {} for {}/{}{}",
                creator.getNickname(), game.getCode(), rule, timeControl,
                listed == Visibility.PUBLIC ? " (public)" : " (by code, invisible to matchmaking)");
        return snapshot(game, userId, List.of());
    }

    /**
     * Quick match (FEATURES.md, priority B1): joins the oldest public room with the
     * same rule and time control, or opens one and waits in it.
     *
     * <p>The bucket lock serialises the find-or-create, so two players who press the
     * button at the same moment do not each open a room of their own. Within the
     * lock, {@code FOR UPDATE SKIP LOCKED} picks the row without queuing behind a
     * room another request is already taking.
     *
     * <p>With no colour asked for, a quick-play room is opened as {@code ANY}: the
     * opponent decides when they join.
     */
    @Transactional
    public GameSnapshot quickMatch(
            UUID userId, Rule rule, TimeControl timeControl, ColorChoice color) {
        Instant now = clock.instant();
        User me = lockUser(userId);
        failIfPlaying(userId);
        // A ban is decided by an admin (FEATURES.md, B4) and closes quick match only:
        // rooms by code stay open, so friends can still play.
        if (bans.isActive(userId, now)) {
            throw new ApiException(ApiError.BANNED, "Ranked games are closed for this account");
        }

        lockMatchmakingBucket(rule, timeControl);

        GameProperties.Matchmaking matchmaking = properties.matchmaking();
        Optional<GameEntity> waiting = games.findWaitingRankedForUpdate(
                rule.name(),
                timeControl.name(),
                me.getRating(),
                userId,
                matchmaking.bandBase(),
                matchmaking.bandStep(),
                matchmaking.bandStepSeconds(),
                matchmaking.bandMax(),
                now);
        if (waiting.isPresent()) {
            GameEntity game = waiting.get();
            game.join(userId, color, now);
            events.publishEvent(new GameChanged(game.getId(), GameEventType.OPPONENT_JOINED));
            log.info("quick match: {} joined room {}, which waited {} s",
                    me.getNickname(), game.getCode(),
                    Duration.between(game.getCreatedAt(), now).toSeconds());
            return snapshot(game, userId, List.of());
        }

        // Quick play is ranked and leaves the colour open unless one was asked for.
        ColorChoice creatorColor = color == null ? ColorChoice.ANY : color;
        GameEntity game = GameEntity.waitingRoom(
                nextCode(), rule, timeControl, userId, creatorColor, Visibility.PUBLIC, true, now);
        games.save(game);
        events.publishEvent(new GameChanged(game.getId(), GameEventType.GAME_STATE));
        // The line that explains a search which "does nothing": what the seeker asked for
        // and with which rating decide whom they can be paired with, and both are here.
        // Two such lines from two phones with different settings are the whole answer.
        log.info("quick match: {} (rating {}) opened room {} for {}/{}: nothing waiting matched",
                me.getNickname(), me.getRating(), game.getCode(), rule, timeControl);
        return snapshot(game, userId, List.of());
    }

    /**
     * Public rooms waiting for an opponent, oldest first (FEATURES.md, lobby).
     *
     * <p>All three filters are optional: {@code rule} and {@code timeControl} are the
     * settings of the room, {@code color} the colour its creator took — or
     * {@code ColorChoice.ANY} for the rooms where the joiner still picks.
     */
    @Transactional(readOnly = true)
    public List<LobbyGameView> lobby(
            UUID userId, Rule rule, TimeControl timeControl, ColorChoice color) {
        List<GameEntity> rooms = games.findLobby(
                rule == null ? null : rule.name(),
                timeControl == null ? null : timeControl.name(),
                color == null ? null : color.name(),
                userId,
                LOBBY_LIMIT,
                clock.instant());
        List<UUID> creators = rooms.stream()
                .map(GameEntity::getBlackUserId)
                .filter(Objects::nonNull)
                .toList();
        Map<UUID, User> byId = new HashMap<>();
        users.findAllById(creators).forEach(user -> byId.put(user.getId(), user));

        return rooms.stream()
                .map(room -> {
                    User creator = byId.get(room.getBlackUserId());
                    return new LobbyGameView(
                            room.getId(),
                            room.getCode(),
                            room.getRule().name(),
                            room.getTimeControl().name(),
                            room.getCreatorColor().name(),
                            creator == null ? null : creator.getNickname(),
                            creator == null ? null : creator.getRating(),
                            room.isRanked(),
                            room.getCreatedAt());
                })
                .toList();
    }

    /**
     * A player's finished games, newest first (FEATURES.md, B2). Games still running
     * and waiting rooms nobody joined are not history.
     */
    @Transactional(readOnly = true)
    public List<GameHistoryView> history(UUID userId, int limit) {
        int capped = Math.min(Math.max(limit, 1), HISTORY_LIMIT);
        List<GameEntity> finished = games.findHistory(
                userId, GameStatus.FINISHED, PageRequest.of(0, capped));

        List<UUID> opponents = finished.stream()
                .map(game -> game.colourOf(userId) == Stone.BLACK
                        ? game.getWhiteUserId()
                        : game.getBlackUserId())
                .filter(Objects::nonNull)
                .toList();
        Map<UUID, User> byId = new HashMap<>();
        users.findAllById(opponents).forEach(user -> byId.put(user.getId(), user));

        return finished.stream()
                .map(game -> {
                    Stone me = game.colourOf(userId);
                    UUID opponentId = me == Stone.BLACK
                            ? game.getWhiteUserId()
                            : game.getBlackUserId();
                    User opponent = byId.get(opponentId);
                    Integer delta = me == Stone.BLACK
                            ? game.getBlackRatingDelta()
                            : game.getWhiteRatingDelta();
                    return new GameHistoryView(
                            game.getId(),
                            game.getRule().name(),
                            game.getTimeControl().name(),
                            game.isRanked(),
                            game.getResult().name(),
                            game.getFinishReason().name(),
                            me == null ? null : me.name(),
                            opponent == null ? null : opponent.getNickname(),
                            opponent == null ? null : opponent.getRating(),
                            opponent != null && opponent.isDeleted(),
                            delta,
                            game.getFinishedAt(),
                            Math.max(0, game.getPly() - 1));
                })
                .toList();
    }

    /**
     * Closes public rooms nobody joined in time, so the lobby does not fill with
     * ghosts. Private rooms are left alone: their creator may be waiting for a
     * particular person.
     */
    @Transactional
    public int expireWaitingRooms() {
        Instant now = clock.instant();
        Duration ttl = properties.matchmaking().roomTtl();
        int expired = 0;
        for (GameEntity room : games.findByStatus(GameStatus.WAITING)) {
            if (room.getVisibility() != Visibility.PUBLIC
                    || !room.getCreatedAt().plus(ttl).isBefore(now)) {
                continue;
            }
            room.abandon(now);
            events.publishEvent(new GameChanged(room.getId(), GameEventType.GAME_STATE));
            expired++;
        }
        return expired;
    }

    /**
     * Serialises quick match for the rest of the transaction on a (rule, clock)
     * bucket. The lock lives in Postgres, so it holds across application instances.
     */
    private void lockMatchmakingBucket(Rule rule, TimeControl timeControl) {
        entityManager.createNativeQuery(
                        "select pg_advisory_xact_lock(hashtext('gomoku-matchmaking'), hashtext(?1))")
                .setParameter(1, rule.name() + ':' + timeControl.name())
                .getResultList();
    }

    @Transactional
    public GameSnapshot join(UUID userId, String rawCode, ColorChoice joinerColor) {
        Instant now = clock.instant();

        String code = rawCode.trim().toUpperCase(Locale.ROOT);
        GameEntity game = games.findByCodeAndStatusIn(code, List.of(GameStatus.WAITING))
                .orElseThrow(() -> {
                    boolean started = games.existsByCodeAndStatusIn(code, STARTED);
                    return new ApiException(
                            started ? ApiError.ROOM_FULL : ApiError.ROOM_NOT_FOUND,
                            started ? "This room is already full" : "No room with that code");
                });

        // Own code is a more useful answer than "you are already playing".
        if (game.getBlackUserId().equals(userId)) {
            throw new ApiException(ApiError.SELF_JOIN, "You cannot join your own room");
        }

        User joiner = lockUser(userId);
        failIfPlaying(userId);

        game.join(userId, joinerColor, now);
        events.publishEvent(new GameChanged(game.getId(), GameEventType.OPPONENT_JOINED));
        log.info("room: {} joined room {} by code, the game is on",
                joiner.getNickname(), game.getCode());
        return snapshot(game, userId, List.of());
    }

    @Transactional(readOnly = true)
    public GameSnapshot get(UUID userId, UUID gameId) {
        return snapshotFor(userId, gameId);
    }

    /** The game as one of its players sees it; also used when pushing events. */
    @Transactional(readOnly = true)
    public GameSnapshot snapshotFor(UUID userId, UUID gameId) {
        GameEntity game = load(gameId);
        assertParticipant(game, userId);
        return snapshot(game, userId, movesOf(gameId));
    }

    /** The open game of a player, if any — used by the socket on connect. */
    @Transactional(readOnly = true)
    public Optional<UUID> openGameFor(UUID userId) {
        return games.findOpenFor(userId, OPEN).map(GameEntity::getId);
    }

    /** Both players of a game, for pushing events to their sockets. */
    @Transactional(readOnly = true)
    public List<UUID> participantsOf(UUID gameId) {
        GameEntity game = load(gameId);
        return Stream.of(game.getBlackUserId(), game.getWhiteUserId()).filter(Objects::nonNull).toList();
    }

    // ---- game actions -----------------------------------------------------

    @Transactional
    public GameSnapshot move(UUID userId, UUID gameId, int ply, int x, int y) {
        Instant now = clock.instant();
        GameEntity game = load(gameId);
        assertParticipant(game, userId);

        // A flag that fell before this request wins over the move itself.
        expireIfFlagged(game, now);
        if (game.getStatus() != GameStatus.ACTIVE) {
            throw new ApiException(ApiError.GAME_FINISHED, "The game is not running");
        }
        // While a request is pending the opponent answers it instead of moving.
        if (game.hasPendingUndo() || game.hasPendingDraw()) {
            throw new ApiException(
                    game.hasPendingUndo()
                            ? ApiError.UNDO_ALREADY_REQUESTED
                            : ApiError.DRAW_ALREADY_REQUESTED,
                    "Answer the pending request first");
        }

        Stone colour = game.colourOf(userId);
        if (game.turn() != colour) {
            throw new ApiException(ApiError.NOT_YOUR_TURN, "It is the other player's turn",
                    Map.of("turn", game.turn().name()));
        }
        if (ply != game.getPly()) {
            throw new ApiException(ApiError.WRONG_PLY, "Wrong move number",
                    Map.of("expectedPly", game.getPly()));
        }

        Board board = boardOf(movesOf(gameId));
        Referee.MoveResult result = Referee.apply(board, x, y, colour, game.getRule());
        switch (result.outcome()) {
            case INVALID -> throw new ApiException(ApiError.OUT_OF_BOARD, "Cell is outside the board");
            case OCCUPIED -> throw new ApiException(ApiError.CELL_OCCUPIED, "Cell is already taken");
            default -> {
                // PLAYED: the stone is on the board and the position is judged below.
            }
        }

        Long remainingAfter = chargeClock(game, colour, now);
        moves.save(new MoveEntity(gameId, ply, x, y, colour, now, remainingAfter));
        finishIfOver(game, result, colour, now);

        events.publishEvent(new GameChanged(
                gameId,
                game.getStatus() == GameStatus.FINISHED
                        ? GameEventType.GAME_FINISHED
                        : GameEventType.MOVE_APPLIED));
        return snapshot(game, userId, movesOf(gameId));
    }

    @Transactional
    public GameSnapshot resign(UUID userId, UUID gameId) {
        Instant now = clock.instant();
        GameEntity game = load(gameId);
        assertParticipant(game, userId);

        expireIfFlagged(game, now);
        if (game.getStatus() != GameStatus.ACTIVE) {
            throw new ApiException(ApiError.GAME_FINISHED, "The game is not running");
        }

        Stone colour = game.colourOf(userId);
        finishAndSettle(
                game,
                colour == Stone.BLACK ? GameResult.WHITE_WIN : GameResult.BLACK_WIN,
                FinishReason.RESIGN,
                now);
        events.publishEvent(new GameChanged(gameId, GameEventType.GAME_FINISHED));
        return snapshot(game, userId, movesOf(gameId));
    }

    /** Leaving a waiting room closes it; leaving a running game is a resignation. */
    @Transactional
    public GameSnapshot leave(UUID userId, UUID gameId) {
        Instant now = clock.instant();
        GameEntity game = load(gameId);
        assertParticipant(game, userId);

        if (game.getStatus() == GameStatus.WAITING) {
            game.abandon(now);
        } else if (game.getStatus() == GameStatus.ACTIVE) {
            expireIfFlagged(game, now);
            if (game.getStatus() == GameStatus.ACTIVE) {
                Stone colour = game.colourOf(userId);
                finishAndSettle(
                        game,
                        colour == Stone.BLACK ? GameResult.WHITE_WIN : GameResult.BLACK_WIN,
                        FinishReason.ABANDON,
                        now);
            }
        }
        events.publishEvent(new GameChanged(gameId, GameEventType.GAME_FINISHED));
        return snapshot(game, userId, movesOf(gameId));
    }

    // ---- rematch ----------------------------------------------------------

    /**
     * Offers a rematch of a finished game (FEATURES.md).
     *
     * <p>A rematch is a proposal, not a commitment: the caller opens a private room
     * with the same rule and clock but with the colours swapped — they take the colour
     * they did not play — and the finished game remembers who offered it and until
     * when. The opponent answers with {@code rematch-decision}, and pressing the same
     * button on the finished screen counts as that answer.
     *
     * <p>Calling again while one's own offer waits is idempotent: the offerer gets the
     * finished game back, with no second room and no second attempt. A refusal or a
     * timeout costs the offerer one of {@code app.game.rematch.limit} attempts, so an
     * offer cannot be used to pester the opponent.
     *
     * <p>The rematch keeps {@code ranked} of the original, so two players who met by
     * quick match play another rated game — but privately, so nobody else joins.
     */
    @Transactional
    public GameSnapshot rematch(UUID userId, UUID gameId) {
        Instant now = clock.instant();
        GameEntity game = load(gameId);
        assertParticipant(game, userId);
        if (game.getStatus() != GameStatus.FINISHED) {
            throw new ApiException(
                    ApiError.REMATCH_NOT_ALLOWED, "Only a finished game can be rematched");
        }

        if (game.hasPendingRematch()) {
            if (game.getRematchRequestedBy().equals(userId)) {
                // The offerer came back to the old screen: the offer already stands.
                return snapshot(game, userId, movesOf(gameId));
            }
            // The opponent pressed the same button: that is their consent.
            return acceptRematch(game, userId, now);
        }

        Stone me = game.colourOf(userId);
        if (game.rematchUsedBy(me) >= properties.rematch().limit()) {
            throw new ApiException(ApiError.REMATCH_LIMIT_REACHED, "No rematch offers left");
        }

        lockUser(userId);
        failIfPlaying(userId);

        // Colours swap: the offerer takes the colour they did not play.
        ColorChoice myColour = me == Stone.BLACK ? ColorChoice.WHITE : ColorChoice.BLACK;
        GameEntity room = GameEntity.waitingRoom(
                nextCode(),
                game.getRule(),
                game.getTimeControl(),
                userId,
                myColour,
                Visibility.PRIVATE,
                game.isRanked(),
                now);
        games.save(room);
        game.offerRematch(room.getId());
        game.requestRematch(userId, now.plus(properties.rematch().decisionTimeout()));
        // Tell the opponent about the offer: their finished screen shows it.
        events.publishEvent(new GameChanged(gameId, GameEventType.REMATCH_OFFERED));
        return snapshot(game, userId, movesOf(gameId));
    }

    /**
     * The opponent answers a rematch offer. As with a draw, a late answer counts as a
     * refusal: the deadline belongs to the server, and the same rule closes an offer
     * nobody answered at all.
     */
    @Transactional
    public GameSnapshot decideRematch(UUID userId, UUID gameId, boolean accept) {
        Instant now = clock.instant();
        GameEntity game = load(gameId);
        assertParticipant(game, userId);

        if (!game.hasPendingRematch()) {
            throw new ApiException(ApiError.REMATCH_NOT_REQUESTED, "There is no rematch offer");
        }
        if (game.getRematchRequestedBy().equals(userId)) {
            throw new ApiException(ApiError.REMATCH_NOT_REQUESTED, "The opponent decides, not the offerer");
        }

        if (!accept) {
            return refuseRematch(game, userId, now);
        }
        return acceptRematch(game, userId, now);
    }

    /**
     * Takes the caller's own offer back. Unlike a refusal this is not pestering, so no
     * attempt is spent; the room the offer had opened is closed all the same.
     */
    @Transactional
    public GameSnapshot cancelRematch(UUID userId, UUID gameId) {
        Instant now = clock.instant();
        GameEntity game = load(gameId);
        assertParticipant(game, userId);

        if (!game.hasPendingRematch() || !game.getRematchRequestedBy().equals(userId)) {
            throw new ApiException(
                    ApiError.REMATCH_NOT_REQUESTED, "There is no rematch offer of yours");
        }

        game.clearRematchRequest();
        abandonRematchRoom(game, now);
        events.publishEvent(new GameChanged(gameId, GameEventType.REMATCH_DECIDED));
        return snapshot(game, userId, movesOf(gameId));
    }

    /**
     * Joins the answering player into the room the offer opened; the waiting offerer is
     * moved to the new game by {@code OPPONENT_JOINED}, exactly as a room joined by code
     * moves its creator.
     */
    private GameSnapshot acceptRematch(GameEntity game, UUID userId, Instant now) {
        GameEntity room = offeredRoom(game);
        Instant deadline = game.getRematchDeadline();
        if (room == null || deadline == null || !now.isBefore(deadline)) {
            // The room is gone (its offerer left it) or the answer came too late: both
            // mean "no", so the offerer spends an attempt instead of getting the game.
            return refuseRematch(game, userId, now);
        }

        game.clearRematchRequest();
        lockUser(userId);
        failIfPlaying(userId);
        room.join(userId, null, now);
        // The finished screen of both players has to learn that the offer was answered;
        // the room then tells the waiting offerer that their opponent arrived.
        events.publishEvent(new GameChanged(game.getId(), GameEventType.REMATCH_DECIDED));
        events.publishEvent(new GameChanged(room.getId(), GameEventType.OPPONENT_JOINED));
        return snapshot(room, userId, movesOf(room.getId()));
    }

    /** Refuses a pending offer: the offerer spends an attempt and the room is abandoned. */
    private GameSnapshot refuseRematch(GameEntity game, UUID userId, Instant now) {
        refusePendingRematch(game, now);
        events.publishEvent(new GameChanged(game.getId(), GameEventType.REMATCH_DECIDED));
        return snapshot(game, userId, movesOf(game.getId()));
    }

    /**
     * Closes rematch offers nobody answered, so an offer cannot outlive its deadline
     * even if the opponent has gone offline.
     *
     * @return how many offers were refused by this call
     */
    @Transactional
    public int expireRematchRequests() {
        Instant now = clock.instant();
        int expired = 0;
        for (GameEntity game : games.findByStatus(GameStatus.FINISHED)) {
            if (!game.hasPendingRematch() || now.isBefore(game.getRematchDeadline())) {
                continue;
            }
            refusePendingRematch(game, now);
            events.publishEvent(new GameChanged(game.getId(), GameEventType.REMATCH_DECIDED));
            expired++;
        }
        return expired;
    }

    /** Spends the offerer's attempt and closes both the offer and the room it opened. */
    private void refusePendingRematch(GameEntity game, Instant now) {
        game.spendRematchAttempt(game.getRematchRequestedBy());
        game.clearRematchRequest();
        abandonRematchRoom(game, now);
    }

    /** The room a pending offer points at, or null when it is missing or no longer waits. */
    private GameEntity offeredRoom(GameEntity game) {
        if (game.getRematchGameId() == null) {
            return null;
        }
        return games.findById(game.getRematchGameId())
                .filter(room -> room.getStatus() == GameStatus.WAITING)
                .orElse(null);
    }

    /** Closes the room an offer opened, so nobody can join it any more. */
    private void abandonRematchRoom(GameEntity game, Instant now) {
        UUID roomId = game.getRematchGameId();
        if (roomId == null) {
            return;
        }
        games.findById(roomId)
                .filter(room -> room.getStatus() == GameStatus.WAITING)
                .ifPresent(room -> room.abandon(now));
    }

    // ---- undo requests ----------------------------------------------------
    /**
     * Asks the opponent to take the last move back.
     *
     * <p>Allowed only in the first seconds after the move ({@code app.game.undo.window}),
     * once per move and at most {@code app.game.undo.limit} times per game. While the
     * request is pending the only running clock — the opponent's — is frozen.
     */
    @Transactional
    public GameSnapshot requestUndo(UUID userId, UUID gameId) {
        Instant now = clock.instant();
        GameEntity game = load(gameId);
        assertParticipant(game, userId);

        expireIfFlagged(game, now);
        requireActive(game);

        if (game.hasPendingUndo()) {
            throw new ApiException(ApiError.UNDO_ALREADY_REQUESTED, "An undo request is already pending");
        }
        if (game.hasPendingDraw()) {
            throw new ApiException(ApiError.REQUEST_ALREADY_PENDING, "Answer the draw offer first");
        }

        Stone me = game.colourOf(userId);
        if (game.turn() == me) {
            throw new ApiException(ApiError.UNDO_NOT_ALLOWED, "You have no move to take back");
        }

        List<MoveEntity> played = movesOf(gameId);
        MoveEntity last = played.isEmpty() ? null : played.getLast();
        if (last == null || last.getColor() != me) {
            throw new ApiException(ApiError.UNDO_TOO_LATE, "The opponent has already moved");
        }
        if (Duration.between(last.getPlayedAt(), now).compareTo(properties.undo().window()) > 0) {
            throw new ApiException(ApiError.UNDO_TOO_LATE, "Too late to take the move back");
        }
        if (last.isUndoRequested()) {
            throw new ApiException(ApiError.UNDO_ALREADY_REQUESTED, "This move was already asked about");
        }
        if (game.undosUsedBy(me) >= properties.undo().limit()) {
            throw new ApiException(ApiError.UNDO_LIMIT_REACHED, "No undo requests left");
        }

        last.markUndoRequested();
        game.requestUndo(userId, last.getPly(), now.plus(properties.undo().decisionTimeout()));

        if (game.getTimeControl().isTimed()) {
            Stone toMove = game.turn();
            long stored = Objects.requireNonNull(game.remainingOf(toMove), "timed game without a clock");
            game.freezeClock(toMove, ClockCalculator.remainingAt(now, game.getTurnStartedAt(), stored));
        }

        events.publishEvent(new GameChanged(gameId, GameEventType.UNDO_REQUESTED));
        return snapshot(game, userId, played);
    }

    /**
     * The opponent answers. A late answer counts as a refusal: the deadline belongs to
     * the server, and the same rule closes a request nobody answered at all.
     */
    @Transactional
    public GameSnapshot decideUndo(UUID userId, UUID gameId, boolean accept) {
        Instant now = clock.instant();
        GameEntity game = load(gameId);
        assertParticipant(game, userId);
        requireActive(game);

        if (!game.hasPendingUndo()) {
            throw new ApiException(ApiError.UNDO_NOT_REQUESTED, "There is no undo request");
        }
        if (game.getUndoRequestedBy().equals(userId)) {
            throw new ApiException(ApiError.UNDO_NOT_REQUESTED, "The opponent decides, not the requester");
        }

        if (!accept || !now.isBefore(game.getUndoDeadline())) {
            game.clearUndoRequest();
            game.resumeClock(now);
            events.publishEvent(new GameChanged(gameId, GameEventType.UNDO_DECIDED));
            return snapshot(game, userId, movesOf(gameId));
        }

        List<MoveEntity> played = movesOf(gameId);
        MoveEntity undone = played.getLast();
        Stone mover = undone.getColor();

        // The move had earned its increment; taking it back takes the increment too.
        Long remaining = game.getTimeControl().isTimed()
                ? Math.max(0L, Objects.requireNonNull(game.remainingOf(mover), "timed game without a clock")
                        - game.getTimeControl().incrementMs())
                : null;

        game.acceptUndo(mover, undone.getPly(), undone.getX(), undone.getY(), remaining, now);
        moves.delete(undone);

        events.publishEvent(new GameChanged(gameId, GameEventType.UNDO_APPLIED));
        return snapshot(game, userId, movesOf(gameId));
    }

    /**
     * Closes requests nobody answered, so a request cannot outlive its deadline even
     * if the opponent has gone offline. Called by the same sweeper as the clocks.
     *
     * @return how many requests were refused by this call
     */
    @Transactional
    public int expireUndoRequests() {
        Instant now = clock.instant();
        int expired = 0;
        for (GameEntity game : games.findByStatus(GameStatus.ACTIVE)) {
            if (!game.hasPendingUndo() || now.isBefore(game.getUndoDeadline())) {
                continue;
            }
            game.clearUndoRequest();
            game.resumeClock(now);
            events.publishEvent(new GameChanged(game.getId(), GameEventType.UNDO_DECIDED));
            expired++;
        }
        return expired;
    }

    // ---- draw offers ------------------------------------------------------

    /**
     * Offers a draw (FEATURES.md). Unlike an undo, an offer is possible at any moment of
     * a running game; the opponent decides within {@code app.game.draw.decision-timeout}
     * and a refusal or a timeout costs the offerer one of {@code app.game.draw.limit}
     * attempts. While the offer waits, the clock of the player who has to answer stops.
     */
    @Transactional
    public GameSnapshot requestDraw(UUID userId, UUID gameId) {
        Instant now = clock.instant();
        GameEntity game = load(gameId);
        assertParticipant(game, userId);

        expireIfFlagged(game, now);
        requireActive(game);

        if (game.hasPendingUndo() || game.hasPendingDraw()) {
            throw new ApiException(
                    ApiError.REQUEST_ALREADY_PENDING, "Another request is already pending");
        }

        Stone me = game.colourOf(userId);
        if (game.drawsUsedBy(me) >= properties.draw().limit()) {
            throw new ApiException(ApiError.DRAW_LIMIT_REACHED, "No draw offers left");
        }

        game.requestDraw(userId, now.plus(properties.draw().decisionTimeout()));

        Stone responder = game.turn();
        if (responder != me && game.getTimeControl().isTimed()) {
            long stored = Objects.requireNonNull(
                    game.remainingOf(responder), "timed game without a clock");
            game.freezeClock(
                    responder, ClockCalculator.remainingAt(now, game.getTurnStartedAt(), stored));
        }

        events.publishEvent(new GameChanged(gameId, GameEventType.DRAW_OFFERED));
        return snapshot(game, userId, movesOf(gameId));
    }

    /**
     * The opponent answers. As with an undo, a late answer counts as a refusal: the
     * deadline belongs to the server, and the same rule closes an offer nobody answered.
     */
    @Transactional
    public GameSnapshot decideDraw(UUID userId, UUID gameId, boolean accept) {
        Instant now = clock.instant();
        GameEntity game = load(gameId);
        assertParticipant(game, userId);
        requireActive(game);

        if (!game.hasPendingDraw()) {
            throw new ApiException(ApiError.DRAW_NOT_REQUESTED, "There is no draw offer");
        }
        if (game.getDrawRequestedBy().equals(userId)) {
            throw new ApiException(ApiError.DRAW_NOT_REQUESTED, "The opponent decides, not the offerer");
        }

        if (!accept || !now.isBefore(game.getDrawDeadline())) {
            game.clearDrawRequest();
            game.resumeClock(now);
            events.publishEvent(new GameChanged(gameId, GameEventType.DRAW_DECIDED));
            return snapshot(game, userId, movesOf(gameId));
        }

        finishAndSettle(game, GameResult.DRAW, FinishReason.AGREE, now);
        events.publishEvent(new GameChanged(gameId, GameEventType.DRAW_DECIDED));
        return snapshot(game, userId, movesOf(gameId));
    }

    /**
     * Closes draw offers nobody answered, so an offer cannot outlive its deadline even
     * if the opponent has gone offline.
     *
     * @return how many offers were refused by this call
     */
    @Transactional
    public int expireDrawRequests() {
        Instant now = clock.instant();
        int expired = 0;
        for (GameEntity game : games.findByStatus(GameStatus.ACTIVE)) {
            if (!game.hasPendingDraw() || now.isBefore(game.getDrawDeadline())) {
                continue;
            }
            game.clearDrawRequest();
            game.resumeClock(now);
            events.publishEvent(new GameChanged(game.getId(), GameEventType.DRAW_DECIDED));
            expired++;
        }
        return expired;
    }

    // ---- timeouts ---------------------------------------------------------

    /**
     * Finishes every running game whose clock ran out. Called by the sweeper, so a
     * game ends even when both players have gone silent.
     *
     * @return how many games were finished by this call
     */
    @Transactional
    public int expireFlagged() {
        Instant now = clock.instant();
        int finished = 0;
        for (GameEntity game : games.findByStatus(GameStatus.ACTIVE)) {
            expireIfFlagged(game, now);
            if (game.getStatus() != GameStatus.ACTIVE) {
                events.publishEvent(new GameChanged(game.getId(), GameEventType.GAME_FINISHED));
                finished++;
            }
        }
        return finished;
    }

    // ---- internals --------------------------------------------------------

    private static void requireActive(GameEntity game) {
        if (game.getStatus() != GameStatus.ACTIVE) {
            throw new ApiException(ApiError.GAME_FINISHED, "The game is not running");
        }
    }

    private GameEntity load(UUID gameId) {
        return games.findById(gameId)
                .orElseThrow(() -> new ApiException(ApiError.GAME_NOT_FOUND, "No such game"));
    }

    private static void assertParticipant(GameEntity game, UUID userId) {
        if (!game.isParticipant(userId)) {
            throw new ApiException(ApiError.NOT_A_PARTICIPANT, "You are not playing this game");
        }
    }

    /** Locks the account row and returns it, so callers can read the current rating. */
    private User lockUser(UUID userId) {
        return users.lockById(userId)
                .orElseThrow(() -> new ApiException(ApiError.UNAUTHORIZED, "Unknown account"));
    }

    private void failIfPlaying(UUID userId) {
        games.findOpenFor(userId, OPEN).ifPresent(open -> {
            throw new ApiException(
                    ApiError.ACTIVE_GAME_EXISTS,
                    "Finish or leave the current game first",
                    Map.of("gameId", open.getId().toString()));
        });
    }

    private void expireIfFlagged(GameEntity game, Instant now) {
        if (game.getStatus() != GameStatus.ACTIVE || !game.getTimeControl().isTimed()) {
            return;
        }
        Stone mover = game.turn();
        long stored = Objects.requireNonNull(game.remainingOf(mover), "timed game without a clock");

        if (ClockCalculator.hasFlagFallen(now, game.getTurnStartedAt(), stored)) {
            game.flag(mover, now);
            settleRating(game);
        }
    }

    /**
     * Settles the Elo of a finished ranked game, exactly once. Rooms by code are
     * casual and never come here; a game whose deltas are already stored is skipped,
     * so the sweeper and a request cannot both score the same result.
     */
    private void settleRating(GameEntity game) {
        if (!game.isRanked() || game.getBlackRatingDelta() != null) {
            return;
        }
        if (game.getStatus() != GameStatus.FINISHED
                || game.getBlackUserId() == null
                || game.getWhiteUserId() == null) {
            return;
        }
        double blackScore = switch (game.getResult()) {
            case BLACK_WIN -> 1.0;
            case WHITE_WIN -> 0.0;
            case DRAW -> 0.5;
            default -> -1.0;
        };
        if (blackScore < 0) {
            return;
        }

        User black = users.lockById(game.getBlackUserId()).orElse(null);
        User white = users.lockById(game.getWhiteUserId()).orElse(null);
        if (black == null || white == null) {
            return;
        }

        int blackAfter = EloRating.after(black.getRating(), white.getRating(), blackScore);
        int whiteAfter = EloRating.after(white.getRating(), black.getRating(), 1.0 - blackScore);
        game.settleRating(blackAfter - black.getRating(), whiteAfter - white.getRating());
        black.setRating(blackAfter);
        white.setRating(whiteAfter);
    }

    /** Ends a game and settles its rating in one step. */
    private void finishAndSettle(GameEntity game, GameResult result, FinishReason reason, Instant now) {
        game.finish(result, reason, now);
        settleRating(game);
    }

    private Long chargeClock(GameEntity game, Stone mover, Instant now) {
        if (!game.getTimeControl().isTimed()) {
            game.chargeMove(mover, 0L, now);
            return null;
        }
        long stored = Objects.requireNonNull(game.remainingOf(mover), "timed game without a clock");
        long remainingAfter = ClockCalculator.afterMove(
                now, game.getTurnStartedAt(), stored, game.getTimeControl().incrementMs());
        game.chargeMove(mover, remainingAfter, now);
        return remainingAfter;
    }

    private void finishIfOver(GameEntity game, Referee.MoveResult result, Stone colour, Instant now) {
        switch (result.outcome()) {
            case WIN -> finishAndSettle(
                    game,
                    colour == Stone.BLACK ? GameResult.BLACK_WIN : GameResult.WHITE_WIN,
                    FinishReason.FIVE,
                    now);
            case FORBIDDEN -> finishAndSettle(
                    game, GameResult.WHITE_WIN, FinishReason.FORBIDDEN, now);
            case DRAW -> finishAndSettle(game, GameResult.DRAW, FinishReason.NONE, now);
            default -> {
                // The game continues.
            }
        }
    }

    private List<MoveEntity> movesOf(UUID gameId) {
        return moves.findByGameIdOrderByPlyAsc(gameId);
    }

    private static Board boardOf(List<MoveEntity> played) {
        Board board = new Board();
        for (MoveEntity move : played) {
            board.place(move.getX(), move.getY(), move.getColor());
        }
        return board;
    }

    private String nextCode() {
        for (int attempt = 0; attempt < CODE_ATTEMPTS; attempt++) {
            String code = randomCode();
            if (!games.existsByCodeAndStatusIn(code, OPEN)) {
                return code;
            }
        }
        throw new ApiException(ApiError.INTERNAL_ERROR, "Could not allocate a room code");
    }

    private String randomCode() {
        StringBuilder code = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            code.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        }
        return code.toString();
    }

    // ---- snapshots --------------------------------------------------------

    private GameSnapshot snapshot(GameEntity game, UUID viewerId, List<MoveEntity> played) {
        Instant now = clock.instant();
        Map<UUID, User> players = usersOf(game);
        Stone viewer = game.colourOf(viewerId);
        // Whose move it is stays known even while a pending request freezes the clock:
        // `turn` says who plays, `clocks.running` says whether time is spent.
        Stone turn = game.getStatus() == GameStatus.ACTIVE ? game.turn() : null;
        Stone running = turn != null && game.getTurnStartedAt() != null ? turn : null;

        return new GameSnapshot(
                game.getId(),
                game.getCode(),
                game.getRule().name(),
                game.getTimeControl().name(),
                game.getStatus().name(),
                game.isRanked(),
                player(game.getBlackUserId(), players, game.getBlackRatingDelta()),
                player(game.getWhiteUserId(), players, game.getWhiteRatingDelta()),
                viewer == null ? null : viewer.name(),
                game.getPly(),
                turn == null ? null : turn.name(),
                played.stream()
                        .map(m -> new GameSnapshot.MoveView(m.getPly(), m.getX(), m.getY(), m.getColor().name()))
                        .toList(),
                clocksOf(game, now, running),
                now,
                game.getResult().name(),
                game.getFinishReason().name(),
                undoRemainingOf(game, viewer),
                undoView(game, viewer),
                ghostView(game, viewer),
                game.getRematchGameId(),
                rematchOfferedBy(game),
                game.getRematchDeadline(),
                rematchRemainingOf(game, viewer),
                drawRemainingOf(game, viewer),
                drawView(game));
    }

    /** What the "Отмена" button shows: the viewer's attempts left in this game. */
    private int undoRemainingOf(GameEntity game, Stone viewer) {
        if (viewer == null) {
            return 0;
        }
        return Math.max(0, properties.undo().limit() - game.undosUsedBy(viewer));
    }

    /** What the "Ничья" button shows: the viewer's offers left in this game. */
    private int drawRemainingOf(GameEntity game, Stone viewer) {
        if (viewer == null) {
            return 0;
        }
        return Math.max(0, properties.draw().limit() - game.drawsUsedBy(viewer));
    }

    /** What the "Сыграть ещё" button shows: the viewer's offers left in this game. */
    private int rematchRemainingOf(GameEntity game, Stone viewer) {
        if (viewer == null) {
            return 0;
        }
        return Math.max(0, properties.rematch().limit() - game.rematchUsedBy(viewer));
    }

    /** Who offered the pending rematch, as a colour; null when none is pending. */
    private static Stone rematchOfferedBy(GameEntity game) {
        if (!game.hasPendingRematch()) {
            return null;
        }
        return game.colourOf(game.getRematchRequestedBy());
    }

    /** The pending draw offer, if any. */
    private static GameSnapshot.DrawView drawView(GameEntity game) {
        if (!game.hasPendingDraw()) {
            return null;
        }
        Stone offerer = game.colourOf(game.getDrawRequestedBy());
        return new GameSnapshot.DrawView(
                offerer == null ? null : offerer.name(),
                game.getDrawDeadline());
    }

    /** The pending request, if any. */
    private static GameSnapshot.UndoView undoView(GameEntity game, Stone viewer) {
        if (!game.hasPendingUndo() || viewer == null) {
            return null;
        }
        Stone requester = game.colourOf(game.getUndoRequestedBy());
        return new GameSnapshot.UndoView(
                requester == null ? null : requester.name(),
                game.getUndoDeadline(),
                game.getUndoPly() == null ? 0 : game.getUndoPly());
    }

    /**
     * The stone an accepted undo removed. Only its owner sees it: the opponent is not
     * told, so the client cannot draw a ghost that should not be there.
     */
    private static GameSnapshot.MoveView ghostView(GameEntity game, Stone viewer) {
        if (game.getUndoGhostPly() == null
                || game.getUndoGhostColor() == null
                || game.getUndoGhostColor() != viewer) {
            return null;
        }
        return new GameSnapshot.MoveView(
                game.getUndoGhostPly(),
                game.getUndoGhostX(),
                game.getUndoGhostY(),
                game.getUndoGhostColor().name());
    }

    private static GameSnapshot.PlayerView player(
            UUID userId, Map<UUID, User> players, Integer ratingDelta) {
        if (userId == null) {
            return null;
        }
        User user = players.get(userId);
        return new GameSnapshot.PlayerView(
                userId,
                user == null ? null : user.getNickname(),
                user == null ? null : user.getRating(),
                ratingDelta,
                user != null && user.isDeleted());
    }

    private static GameSnapshot.ClockView clocksOf(GameEntity game, Instant now, Stone running) {
        if (!game.getTimeControl().isTimed()) {
            return new GameSnapshot.ClockView(null, null, null);
        }
        return new GameSnapshot.ClockView(
                liveRemaining(game, Stone.BLACK, now, running),
                liveRemaining(game, Stone.WHITE, now, running),
                running == null ? null : running.name());
    }

    private static Long liveRemaining(GameEntity game, Stone colour, Instant now, Stone running) {
        Long stored = game.remainingOf(colour);
        if (stored == null) {
            return null;
        }
        if (running != colour) {
            return stored;
        }
        return ClockCalculator.remainingAt(now, game.getTurnStartedAt(), stored);
    }

    private Map<UUID, User> usersOf(GameEntity game) {
        List<UUID> ids = Stream.of(game.getBlackUserId(), game.getWhiteUserId())
                .filter(Objects::nonNull)
                .toList();
        Map<UUID, User> players = new HashMap<>();
        users.findAllById(ids).forEach(user -> players.put(user.getId(), user));
        return players;
    }
}
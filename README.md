# Backend — сервер для сетевой игры в «Гомоку»

**Java 21 + Spring Boot 4.2 + PostgreSQL 17 + Flyway + Docker.**
Техническое задание — [`../TZ_BACKEND.md`](../TZ_BACKEND.md), действия владельца —
[`../USER_ACTION.md`](../USER_ACTION.md), состояние клиента — [`../Gomoku/README.md`](../Gomoku/README.md).
Ручные операции администратора (вход в админку, SSH, бэкапы, восстановление, модерация) —
[`ADMIN_GUIDE.md`](ADMIN_GUIDE.md).

## Что реализовано (MVP 0.24.0 по ТЗ)

| Блок | Что есть |
|---|---|
| Аккаунты | регистрация/вход по никнейму и паролю, BCrypt, `/me` со статистикой и email; record в `/me` считается **только по рейтинговым партиям** (0.20.0): комната по коду рейтинг не меняет — и статистику рядом с рейтингом тоже (`ProfileStatsTest`) |
| Сброс пароля (0.18.0) | email на профиле (`POST /me/email` под текущим паролем, активируется кодом `POST /me/email/confirm`) и восстановление по коду (`/auth/password-reset/request|confirm`, открытые эндпоинты, ответы не раскрывают аккаунты, после сброса отзываются все сессии). Коды: 6 цифр, 10 минут, 5 неверных вводов. Доставка гибридная (`auth/CodeDelivery`): `SPRING_MAIL_*` → письмо, без них (или при отказе почты) — строка в лог и страница `/admin/codes`; таблица `verification_codes` (`V11__email_reset.sql`) |
| Смена пароля (0.22.0) | `POST /me/password {currentPassword, newPassword, refreshToken?}` → 204: текущий пароль — доказательство владения (иначе `BAD_CREDENTIALS`), новый — минимум 8 символов и максимум 72 **байта** UTF-8 (0.23.0, столько читает BCrypt; ошибка приходит в `details.password`); остальные сессии отзываются, сессия с переданным refresh-токеном остаётся (`PasswordChangeApiTest`) |
| Сессии | JWT access (15 мин) + refresh-токен в БД только хешем, ротация, отзыв; повтор **ротированного** токена завершает все сессии, повтор просто отозванного (выход, смена пароля) — только `401` (0.22.0), иначе старый телефон разлогинивал бы новый |
| Защита | rate limit на `/auth/*` (на адрес и на никнейм), единый формат ошибок с кодами, фиктивный хеш против перебора по времени |
| Здоровье (0.23.0) | `/actuator/health` не зависит от почты: без SMTP (пустые `SPRING_MAIL_*`) сервис всё равно `UP`, Docker-healthcheck проходит. Раньше `MailHealthIndicator` падал с «no password specified?» и контейнер навсегда оставался `unhealthy` (`management.health.mail.enabled=false`, `HealthApiTest`) |
| Бэкапы (0.24.0) | Отдельный контейнер `backup` (образ на PostgreSQL 17, поэтому `pg_dump` совпадает с сервером): дамп раз в сутки, раз в неделю — восстановление в одноразовую базу с проверкой схемы и данных, хранение 14 ежедневных копий + по одной за каждый месяц. Страница `/admin/backups` показывает файлы, статус дампа и проверки, отдаёт копию на скачивание и по кнопке просит внеочередной дамп. Контейнер сам становится `unhealthy`, если свежего дампа нет (`BackupStore`, `BackupAdminTest`, `backup/backup.sh`) |
| Аккаунт | удаление из приложения с обезличиванием (партии соперника остаются) |
| Правила | гомоку и рендзю на Java: overline, 4-4, 3-3, приоритет пятёрки, ничья — те же золотые кейсы, что у клиента |
| Комнаты | создание с правилом, контролем времени (30+30 / 15+10 / 3+2 / без часов) и цветом создателя (`BLACK`/`WHITE`/`ANY`), вход по коду — четырём цифрам (0.17.0: так код проще передать; другое — `VALIDATION_FAILED`); при `ANY` цвет выбирает вошедший |
| Матчмейкинг | публичные комнаты (`visibility=PUBLIC`), список открытых игр (`GET /games/lobby` с фильтрами `?rule=&timeControl=&color=` — 0.19.0 добавил фильтр по цвету создателя, им пользуется отдельный экран клиента), автоподбор по правилу и контролю (`POST /games/quick`) под advisory-lock, TTL публичной комнаты 15 минут |
| Рейтинг | Elo быстрых игр: K=32, старт 1200, дельта и текущий рейтинг в снимке; полоса подбора начинается с ±200 и расширяется на +50 каждые 5 с ожидания до ±600; комнаты по коду рейтинг не трогают (`V5__rating.sql`) |
| История | `GET /games/history` — завершённые партии игрока, новые первыми, с соперником, результатом и дельтой рейтинга; ходы для повтора отдаёт обычный `GET /games/{id}`. Удалённый соперник приходит с `opponentDeleted=true` (0.23.0): ник — заглушка `del_…`, а не имя; в снимке то же в `black`/`white` полем `deleted` |
| Лидеры | `GET /leaderboard` — игроки хотя бы с одной завершённой **ранговой** партией, по рейтингу: место, ник, рейтинг и запись побед/поражений/ничьих одним запросом; В/П/Н — только рейтинговые партии (0.21.0, та же правило, что record в `/me`), дружеские комнаты не дают ни записи, ни места в списке |
| Реванш | Реванш — предложение с ответом, как отмена хода: `POST /games/{id}/rematch` (снимок завершённой партии с `rematchRequestedBy`/`rematchDeadline`/`rematchRemaining`), `POST /games/{id}/rematch-decision {accept}` (при согласии — снимок новой приватной комнаты с обменом цветов), `POST /games/{id}/rematch-cancel` (отзыв). 10 секунд на ответ, 3 попытки на игрока; отказ и таймаут тратят попытку, отзыв — нет |
| Модерация | `POST /games/{id}/block` — больше не сводить эту пару (учитывают и лобби, и автоподбор, в обе стороны); `GET /blocks` и `DELETE /blocks/{id}` — свой чёрный список с разблокировкой (одна жалоба на партию, до 20 в сутки); `POST /games/{id}/report {reason}` — жалоба с игрой и причиной (`V7__moderation.sql`) |
| Ничья | `POST /games/{id}/draw-offer` и `POST /games/{id}/draw-decision {accept}` — протокол как у отмены хода: 10 секунд на ответ, 3 попытки на игрока, часы отвечающего стоят; согласие завершает партию как `DRAW`/`AGREE` и считается в рейтинг (`V8__draw.sql`) |
| Админка | `/admin` (Thymeleaf, вход по нику и паролю аккаунта с ролью `ADMIN`): очередь жалоб с партией и историей аккаунта, решения (`WARN`/`BAN_RANKED`/`BAN_ACCOUNT`/`UNBAN` и другие) с журналом `admin_actions`, страницы ошибок сервера, падений клиента и живых кодов сброса (`/admin/codes` — туда же уходят коды, когда SMTP не настроен); первый админ выдаётся переменной `ADMIN_NICKNAME` (`V9__admin.sql`). **В интернет панель не выставлена:** Caddy отдаёт на `/admin` `403`, а приложение само отклоняет вызов не с локального адреса (`ADMIN_LOCAL_ONLY`, `AdminAccessFilter`) — вход только через SSH-туннель к порту на localhost (`USER_ACTION.md` §12) |
| Ошибки | 5xx пишутся в `error_events` вместе с `requestId` (он же в теле ответа и заголовке `X-Request-Id`); клиентские падения принимает `POST /api/v1/crash-reports` и группирует по отпечатку. Ошибки самого клиента — несуществующий адрес, неверный метод, строка вместо UUID — отдают 404/405 и в `error_events` не попадают |
| Логи вызовов | `RequestLogFilter` пишет строку на каждый вызов API: метод, путь с параметрами, статус, время, ник, `requestId`; тела и заголовки не логируются; `app.log.requests=false` выключает (тесты так и делают). Плюс `GameService` пишет, что решил подбор: создал комнату или вошёл в чужую, с рейтингом и настройками |
| Защита от флуда | Лимиты на аккаунт и адрес: игровые изменяющие вызовы 10/мин, ходы 30/мин, отчёты о падениях 20/час на IP, вход в админку 5 неудач/15 мин; тело запроса ≤ 64 КБ; один сокет на аккаунт; ошибки и падения хранятся 30 дней (`RequestLimitFilter`, `RequestSizeFilter`, `AuthRateLimitFilter`) |
| Страницы для Play | `/legal/privacy` и `/legal/delete-account` — открытые HTML-страницы: политика конфиденциальности (что собирается, сроки, права) и способ удалить аккаунт; контакт — `LEGAL_CONTACT_EMAIL` (`PLAY_RELEASE.md`) |
| Партии | ходы с номером (`ply`), отказы на чужой ход/занятую клетку/неверный номер, сдача, выход |
| Часы | серверные, инкремент после хода, живые значения в снимке, просрочка закрывается планировщиком |
| Отмена хода | запрос в первые 2 с после своего хода, решение соперника за 3 с, лимит 3, заморозка часов отвечающего, призрак снятого камня (`V2__undo.sql`) |
| Реальное время | `/ws/game`: аутентификация в рукопожатии, `GAME_STATE` при подключении, `MOVE_APPLIED`, `GAME_FINISHED`, `OPPONENT_JOINED`, `UNDO_REQUESTED`/`UNDO_DECIDED`/`UNDO_APPLIED` |
| Переподключение | любой снимок (`GET /games/{id}` или событие сокета) содержит всё состояние и `serverTime` |
| Тесты | 204 теста: правила, часы, rate limit, аккаунты, email, сброс и смена пароля, границы пароля в байтах, рейтинговый record профиля и таблицы лидеров, партии, отмена хода, выбор цвета, матчмейкинг (включая фильтры лобби), Elo, история с удалённым соперником, health без почты, каталог бэкапов и его страница в админке, сокет — всё на настоящем PostgreSQL через Testcontainers |

## Запуск

Нужны **JDK 21** и **запущенный Docker**.

```powershell
# 1. конфигурация
Copy-Item .env.example .env      # заполнить POSTGRES_PASSWORD и JWT_SECRET

# 2. весь стенд: приложение + база, миграции применяются при старте
docker compose up --build        # живость: http://localhost:8080/actuator/health
                                 # документация API: http://localhost:8080/swagger-ui.html

# 3. только сборка и тесты
$env:JAVA_HOME = '<путь к JDK 21>'   # например C:\Users\<вы>\.jdks\openjdk-21.0.2
.\gradlew test
```

Gradle должен работать на JDK 21 или новее: компилятор закреплён через
`options.release = 21`.

Проверка compose-файла без запуска: `docker compose config`.

## Развёртывание

Образ для прода собирает GitHub Actions (`.github/workflows/image.yml`): сначала прогон
204 теста, затем публикация в GHCR двух образов — приложения (`ghcr.io/tattletalestrangler/gomokubackend`)
и бэкапа (`ghcr.io/tattletalestrangler/gomokubackup`) с одинаковыми тегами `latest`,
версией сервера из `build.gradle.kts` и `sha-<короткий хеш>`. Образ без зелёных тестов
не публикуется.

```bash
# на сервере: только запуск готового образа — ни JDK, ни Gradle, ни сборки
git clone https://github.com/TattletaleStrangler/GomokuBackend.git /opt/gomoku
cd /opt/gomoku
cp .env.example .env      # POSTGRES_PASSWORD, JWT_SECRET, ADMIN_NICKNAME,
                          # LEGAL_CONTACT_EMAIL, SITE_ADDRESS — домен с A-записью сюда
docker compose -f docker-compose.prod.yml up -d
curl https://<домен>/actuator/health        # сертификат Caddy выписывает сам
```

`docker-compose.prod.yml` рассчитан на контейнерный хостинг (Portainer на
dockerhosting.ru, Docker VPS и подобное): четыре сервиса — база, приложение, **Caddy**,
который терминирует TLS и является единственным публичным входом (порты 80 и 443;
сертификат Let's Encrypt выписывается и продлевается автоматически для `SITE_ADDRESS`),
и **backup** — резервные копии (раздел «Бэкапы» ниже). Само приложение публикуется
только на localhost (`APP_PORT`), поэтому `X-Forwarded-For` из интернета подменить
нельзя и лимиты по адресу работают честно. База наружу не публикуется, память
ограничена (`APP_MEM_LIMIT`/`DB_MEM_LIMIT`/`CADDY_MEM_LIMIT`/`BACKUP_MEM_LIMIT`),
Swagger выключен, версия образа задаётся `IMAGE_TAG`, версия образа бэкапа —
`BACKUP_IMAGE_TAG`. Пакет `gomokubackup` в GHCR тоже по умолчанию приватный: либо
сделайте его публичным, либо добавьте тот же registry с PAT в Portainer. Том
`caddy_data` хранит сертификаты — удалять его нельзя; тома `pg_backups` и
`pg_backup_requests` удалять нельзя тоже: в первом лежат копии базы. Пошаговая
инструкция для Portainer — [`../USER_ACTION.md`](../USER_ACTION.md) §13, требования к
серверу — [`../TZ_BACKEND.md`](../TZ_BACKEND.md) §14.

## Бэкапы

Копии снимает отдельный контейнер `backup` (`backup/`), а не приложение: он собран на
той же `postgres:17-alpine`, что и база, поэтому `pg_dump` всегда совпадает с версией
сервера, и бэкапы продолжаются, даже если приложение перезапускается или лежит.
Приложение образ без `pg_dump` не содержит намеренно.

Что происходит:

- **ежедневно** (`BACKUP_CRON`, по умолчанию 03:00 UTC) — `pg_dump -Fc` в
  `/backups/gomoku-ГГГГ-ММ-ДД_ЧЧММСС.dump` плюс `.sha256` рядом; при старте контейнера
  первый дамп снимается сразу (`BACKUP_ON_START=true`), чтобы первый запуск не ждал суток;
- **еженедельно** (`BACKUP_VERIFY_CRON`, воскресенье 04:00 UTC) — самый свежий дамп
  восстанавливается в одноразовую базу `gomoku_verify_*`: проверяются контрольная
  сумма, `pg_restore`, обязательные таблицы, история Flyway и чтение строк, после чего
  база удаляется. Без такой проверки бэкап — надежда, а не копия. Проверке нужно право
  `CREATEDB` у пользователя БД — у пользователя из compose (`POSTGRES_USER`) оно есть;
  на управляемой базе без него проверка честно упадёт и покажет ошибку на странице;
- **хранение** — 14 ежедневных копий плюс первая копия каждого месяца за полгода
  (`BACKUP_KEEP_DAYS`/`BACKUP_KEEP_MONTHS`): месячные точки нужны, если порчу данных
  заметили слишком поздно, когда дневных копий уже нет;
- **healthcheck** — контейнер становится `unhealthy`, если свежего дампа нет
  (`BACKUP_MAX_AGE_HOURS`, 36 ч) или последний дамп упал. Видно в `docker ps` и Portainer.

Забрать копию с сервера: админка → **Бэкапы** (`/admin/backups`) → «скачать». Страница
показывает файлы, размеры, результат последнего дампа и последней проверки; кнопка
«Сделать сейчас» просит внеочередной дамп (запрос — файл в томе `pg_backup_requests`,
контейнер отвечает за пару секунд). Копия на том же диске не защищает от потери
сервера, поэтому скачанный файл надо хранить отдельно. Доступ к странице — как ко всей
панели: только через SSH-туннель (`USER_ACTION.md` §12).

Восстановление (дампы смонтированы в контейнер базы только для чтения):

```bash
# 1. Остановить приложение, чтобы в базу никто не писал
docker compose -f docker-compose.prod.yml stop app
# 2. Пересоздать базу и залить в неё копию
docker compose -f docker-compose.prod.yml exec -T postgres dropdb -U gomoku gomoku
docker compose -f docker-compose.prod.yml exec -T postgres createdb -U gomoku gomoku
docker compose -f docker-compose.prod.yml exec -T postgres \
  pg_restore -U gomoku -d gomoku --no-owner --no-privileges --exit-on-error \
  /backups/gomoku-2026-12-05_030000.dump
# 3. Поднять приложение: Flyway увидит свою историю и ничего не тронет
docker compose -f docker-compose.prod.yml start app
curl -fsS http://127.0.0.1:8080/actuator/health
```

Переменные: `BACKUP_IMAGE_TAG`, `BACKUP_CRON`, `BACKUP_VERIFY_CRON`,
`BACKUP_KEEP_DAYS`, `BACKUP_KEEP_MONTHS`, `BACKUP_ON_START`, `BACKUP_MAX_AGE_HOURS` —
см. `.env.example`. Отправка копий в облако пока не автоматизирована: файл скачивается
из админки; `backup/backup.sh` — единственное место, куда добавлять отправку, когда
появится хранилище.

## Логи

Каждый вызов API оставляет одну строку — её пишет `common/RequestLogFilter`:

```
10:41:07.331 INFO  c.o.g.b.common.RequestLogFilter : GET /api/v1/games/lobby?rule=RENJU -> 200 (11 ms) user=ann requestId=-
10:41:09.002 INFO  c.o.g.b.game.GameService       : room: ann created 4821 for RENJU/BLITZ (by code, invisible to matchmaking)
10:41:12.480 INFO  c.o.g.b.game.GameService       : room: bob joined room 4821 by code, the game is on
10:41:20.104 INFO  c.o.g.b.game.GameService       : quick match: ann (rating 1200) opened room 0317 for RENJU/BLITZ: nothing waiting matched
10:41:26.900 INFO  c.o.g.b.game.GameService       : quick match: bob joined room 0317, which waited 6 s
```

Когда SMTP не настроен (`SPRING_MAIL_*` пусты) или реле не ответило, код сброса
читается прямо здесь — доставка гибридная, а та же строка видна на `/admin/codes`:

```
2026-11-30 01:02:11 INFO c.o.g.b.auth.CodeDelivery : code: password reset for ann (ann@example.com) is 482912 — no SMTP relay, copy it from here or /admin/codes
```

Зачем: до 0.14.0 неудачный поиск соперника не оставлял следов вообще. Эндпоинт не
ошибается — он открывает комнату и ждёт, — а отказы игровых вызовов это 4xx, тогда как
админка собирает только 5xx. Теперь видно, отправил ли телефон запрос и что вернулось.

Комната по коду и комната подбора — разные вещи, и по логу это сразу видно: созданная
кнопкой «Создать» комната приватная, подбор её не видит (в строке так и написано), а
`quick match` работает только с публичными ранговыми комнатами. Два кода на двух
телефонах при этом означают, что каждый открыл свою комнату.

Что попадает в строку: метод, путь **с параметрами** (там живут фильтры лобби), статус,
длительность, ник из токена (или `-`, если вызов отклонён до аутентификации) и `requestId`.
**Тела запросов и заголовки не логируются** — в них пароли и токены.

Где смотреть:

```powershell
docker compose -f docker-compose.prod.yml logs -f app          # SSH
# Portainer: Containers → gomoku-app-1 → Logs
docker compose -f docker-compose.prod.yml logs app | Select-String "quick match"
```

Выключить: `app.log.requests=false` (тесты выключают его сами, иначе 204 теста
заваливает консоль строками).

Что смотреть при жалобе «не находит соперника»: строки `quick match:` с обоих устройств.
Два «opened room … for RENJU/BLITZ» и «… for FREESTYLE/UNTIMED» — разные настройки на
телефонах; два «opened room» с одинаковыми настройками и разными `rating` — разошлась
полоса подбора (±200, растёт на 50 каждые 5 с ожидания до ±600). Ещё пару могут не свести
блокировка и бан — их видно в админке и запросами из `USER_ACTION.md` §13.

## Проверить руками

```powershell
$base = 'http://localhost:8080/api/v1'

# два игрока
$a = Invoke-RestMethod "$base/auth/register" -Method Post -ContentType 'application/json' `
     -Body '{"nickname":"ann","password":"password-123"}'
$b = Invoke-RestMethod "$base/auth/register" -Method Post -ContentType 'application/json' `
     -Body '{"nickname":"bob","password":"password-123"}'

# комната и вход по коду
$game = Invoke-RestMethod "$base/games" -Method Post -ContentType 'application/json' `
     -Headers @{ Authorization = "Bearer $($a.accessToken)" } `
     -Body '{"rule":"RENJU","timeControl":"BLITZ"}'
"код комнаты: $($game.code)"

$joined = Invoke-RestMethod "$base/games/join" -Method Post -ContentType 'application/json' `
     -Headers @{ Authorization = "Bearer $($b.accessToken)" } `
     -Body "{`"code`":`"$($game.code)`"}"

# ход чёрных
Invoke-RestMethod "$base/games/$($game.gameId)/moves" -Method Post -ContentType 'application/json' `
     -Headers @{ Authorization = "Bearer $($a.accessToken)" } `
     -Body '{"ply":1,"x":7,"y":7}'
```

Сокет: `ws://localhost:8080/ws/game` с заголовком `Authorization: Bearer <access>`;
на подключении приходит `GAME_STATE`, дальше — события партии.

## Вне объёма MVP

Матчмейкинг, рейтинг и таблица лидеров, чат, друзья, зрители, push-уведомления,
история партий онлайн в клиенте, e-mail и OAuth — по ТЗ часть 2, следующий этап.

## Лицензия

GPL-3.0-or-later — как у клиента.
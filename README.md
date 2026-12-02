# vk-workspace-mcp

> **Установка через ИИ-агента:** отдайте архив агенту (Claude Code, Cursor, Codex и т. п.) со словами
> «установи» — он прочитает [`START_HERE.md`](START_HERE.md), спросит почту, отправит код и поднимет сервер в Docker.
> Вручную: `./vkmcp.sh start <почта>`, затем `./vkmcp.sh code <КОД>` и `./vkmcp.sh connect`.

Небольшой локальный MCP-сервер для чтения VK Teams (VK WorkSpace) от имени пользователя.
Kotlin, Java 21, Spring Boot 3.5, Spring WebFlux, Spring AI MCP Server (Streamable HTTP).

Только read-only операции: список чатов, сообщения за период, упоминания, ответы, поиск.
Сервер слушает только `127.0.0.1`.

Клиентский API VK Teams недокументирован. Форматы запросов и ответов взяты из
[widmo-ru/vkteams-mcp](https://github.com/widmo-ru/vkteams-mcp) (`docs/live-findings.md`, `CHEATSHEET.md`),
где они проверены на живом on-premise сервере (api v139). Этот сервер дополнительно проверен
на публичном облаке VK WorkSpace (`u.myteam.vmailru.net`, api v150).

## Быстрый старт

Нужны: Docker (или JDK 21), почта, под которой вы входите в VK WorkSpace, и доступ к этой почте.

```bash
./vkmcp.sh start user@example.com         # .env, сборка, контейнер, письмо с кодом
./vkmcp.sh code AB12CD                    # код из письма
./vkmcp.sh connect                        # Claude Code (или: connect cursor / connect print)
./vkmcp.sh check                          # реальный вызов get_chats
```

То же без скрипта:

```bash
cp .env.example .env                      # вписать VKTEAMS_EMAIL
docker compose up -d --build              # сервер на http://127.0.0.1:8765, поднимается вместе с Docker
curl -X POST http://127.0.0.1:8765/auth/request-code          # код придёт на почту
curl -X POST http://127.0.0.1:8765/auth/confirm-code -H "Content-Type: application/json" -d '{"code":"AB12CD"}'
curl http://127.0.0.1:8765/auth/status                          # "authorized": true
claude mcp add --transport http --scope user vk-teams http://127.0.0.1:8765/mcp   # или см. раздел про клиентов
```

Авторизация выполняется один раз: сессия хранится в volume `vkteams-session` и продлевается автоматически.

## Промпт для агента

Агент находит инструкцию сам (`START_HERE.md`, `AGENTS.md`, `CLAUDE.md`, комментарий архива). Если нужно
подтолкнуть его явно, достаточно одной фразы:

```text
Установи VK Teams MCP из этого архива: распакуй в ~ и следуй vk-workspace-mcp/START_HERE.md.
```

Весь сценарий — в [`START_HERE.md`](START_HERE.md); шаги выполняет скрипт `vkmcp.sh`
(`start` → `code` → `connect` → `check`), он же защищает от повторной отправки кода.

## Настройка `application.yml`

```yaml
server:
  address: 127.0.0.1   # только localhost
  port: 8765

vkteams:
  # Вариант A, on-premise: хост, на котором открывается VK Teams; он отдаёт /myteam-config.json,
  # откуда берутся хост API и версия API.
  host: myteam.company.ru
  # Вариант B, публичное облако VK WorkSpace (myteam.mail.ru): myteam-config.json там нет,
  # хост API и версию задаём вручную. Если заданы api-host и api-version, host не нужен.
  api-host: u.myteam.vmailru.net
  api-version: 150
  email: user@example.com         # почта, под которой вы входите в VK Teams; на неё приходит код
  dev-id: ic1DcTU-u6i6jrDP        # публичный devId десктопного клиента; менять не нужно
  session-file: ${user.home}/.vkteams-mcp/session.json   # файл сессии (токен, ключ, aimsid)
  max-concurrent-requests: 4      # лимит параллельных запросов к VK Teams
  history-page-size: 50           # сообщений за один запрос getHistory
  zone: ${user.timezone}          # зона для вывода дат и для дат без смещения
  allowed-hosts: localhost,127.0.0.1,::1   # допустимые Host (защита от DNS rebinding), порт не важен
  allowed-origins: ""             # браузерные Origin, которым можно ходить (по умолчанию никому)
  access-token: ""                # необязательный Bearer-токен для /mcp и /auth/*
```

Любой параметр можно переопределить при запуске: `--vkteams.host=...`, `--vkteams.email=...`
или переменными окружения `VKTEAMS_HOST`, `VKTEAMS_EMAIL`.

Для on-premise версия API (`api-version`) и хост API (`api-urls.main-api`) берутся из
`https://<host>/myteam-config.json` при авторизации и сохраняются в файл сессии. Публичное облако VK WorkSpace
такого файла не отдаёт, поэтому для него `api-host`/`api-version` задаются в конфиге (значения по умолчанию
в `application.yml` соответствуют облаку).

## Запуск

Нужен JDK 21 (Gradle toolchain сам найдёт установленный).

```bash
./gradlew bootRun
```

На Linux/macOS после распаковки zip-архива у `gradlew` может пропасть бит исполнения: `chmod +x gradlew`
(или `sh ./gradlew bootRun`). Окончания строк в репозитории — LF (см. `.gitattributes`); сборка в Docker
сама исправляет права и CRLF у `gradlew`.

Сервер поднимается на `http://127.0.0.1:8765`:

- `POST /mcp` — MCP Streamable HTTP endpoint
- `/auth/*` — первоначальная авторизация

## Запуск в Docker

Образ собирается многоступенчато (JDK 21 для сборки, JRE 21 для запуска), сессия хранится в volume `/data`.
Почта и остальные параметры передаются переменными окружения (`VKTEAMS_EMAIL`, `VKTEAMS_API_HOST`,
`VKTEAMS_API_VERSION`, `VKTEAMS_HOST`, `VKTEAMS_ZONE`), они переопределяют `application.yml`.

### Вариант 1: контейнер поднимается вместе с Docker, клиент ходит по HTTP

```bash
cp .env.example .env        # вписать VKTEAMS_EMAIL
docker compose up -d --build
```

`restart: unless-stopped` поднимает контейнер при старте Docker Desktop. Порт опубликован только на `127.0.0.1:8765`.
Авторизация один раз, как и без Docker:

```bash
curl -X POST http://127.0.0.1:8765/auth/request-code
curl -X POST http://127.0.0.1:8765/auth/confirm-code -H "Content-Type: application/json" -d '{"code":"AB12CD"}'
curl http://127.0.0.1:8765/auth/status
```

Сессия лежит в volume `vkteams-session` и переживает пересборку образа. Конфиг MCP-клиента указывает на URL:

```json
{ "mcpServers": { "vk-teams": { "url": "http://127.0.0.1:8765/mcp" } } }
```

### Вариант 2: образ указывается прямо в конфиге MCP (stdio)

Клиент сам запускает контейнер при старте и общается с ним по stdio (профиль `stdio`).
HTTP-эндпоинты `/auth/*` при этом тоже работают, поэтому порт пробрасывается для первой авторизации.

```json
{
  "mcpServers": {
    "vk-teams": {
      "command": "docker",
      "args": [
        "run", "-i", "--rm",
        "-p", "127.0.0.1:8765:8765",
        "-v", "vkteams-session:/data",
        "-e", "VKTEAMS_EMAIL=user@example.com",
        "-e", "VKTEAMS_API_HOST=u.myteam.vmailru.net",
        "-e", "VKTEAMS_API_VERSION=150",
        "-e", "SPRING_PROFILES_ACTIVE=stdio",
        "--read-only", "--tmpfs", "/tmp", "--cap-drop", "ALL",
        "--security-opt", "no-new-privileges:true",
        "vk-workspace-mcp:latest"
      ]
    }
  }
}
```

Образ нужно собрать заранее: `docker compose build` (или `docker build -t vk-workspace-mcp:latest .`).
Пока клиент держит контейнер запущенным, можно выполнить `curl`-авторизацию по тому же порту; сессия
сохранится в volume `vkteams-session` и будет использоваться всеми последующими запусками.
Для Claude Code: `claude mcp add vk-teams -- docker run -i --rm -p 127.0.0.1:8765:8765 -v vkteams-session:/data -e VKTEAMS_EMAIL=user@example.com -e SPRING_PROFILES_ACTIVE=stdio vk-workspace-mcp:latest`.

Один и тот же volume можно использовать в обоих вариантах, но одновременно два контейнера с `-p 127.0.0.1:8765`
не поднимутся: для stdio-варианта выберите другой порт или остановите compose-контейнер.

## Время жизни сессии

- Токен `a` из `clientLogin` долгоживущий (`expiresIn: 0`): действует, пока его не отзовёт сервер
  (завершение всех сессий из приложения, смена пароля, политика компании).
- `aimsid` выдаётся `startSession` с `sessionTimeout` 30 дней и протухает при неактивности; сервер MCP
  продлевает его автоматически по токену, без участия пользователя.
- Повторный ввод кода нужен только когда `startSession` отказывает по токену: тогда в `/auth/status`
  появляется `"expired": true`, а инструменты отвечают `SESSION_EXPIRED`.

## Первоначальная авторизация

VK Teams присылает одноразовый код на почту из `vkteams.email`.

```bash
# 1. запросить код (письмо приходит на vkteams.email)
curl -X POST http://127.0.0.1:8765/auth/request-code

# 2. подтвердить код из письма
curl -X POST http://127.0.0.1:8765/auth/confirm-code \
     -H 'Content-Type: application/json' \
     -d '{"code":"AB12CD"}'

# 3. проверить состояние
curl http://127.0.0.1:8765/auth/status
```

Если код введён неверно, VK Teams отвечает отказом и **новое письмо не отправляется** — можно ввести код
ещё раз. Повторный `request-code` отправляет новый код и делает старый недействительным.

После подтверждения сессия (долгоживущий токен `a`, ключ сессии, `aimsid`, `fetchBaseURL`) сохраняется
в `vkteams.session-file` и переиспользуется при перезапуске. Файл создаётся с правами только для владельца
(`rw-------` на POSIX, ACL «только владелец» на Windows) и исключён из Git через `.gitignore`.

Истёкший `aimsid` продлевается автоматически через `startSession` по токену. Если сервер отказывает
в продлении, файл помечается `expired: true`, инструменты возвращают ошибку `SESSION_EXPIRED`,
и нужно заново пройти `request-code` / `confirm-code`.

Токены, `aimsid` и содержимое ответов VK Teams в логи не пишутся.

## Безопасность

`/mcp` и `/auth/*` действуют от имени вашего пользователя VK Teams, поэтому каждый HTTP-запрос проверяется:

- **`Host`** должен быть локальным именем из `vkteams.allowed-hosts` (`localhost`, `127.0.0.1`, `::1`; порт не важен).
  Это защита от DNS rebinding: веб-страница, чей домен резолвится в `127.0.0.1`, всё равно присылает свой домен
  в `Host` и получает `403`.
- **`Origin`** (его присылают только браузеры) должен быть в `vkteams.allowed-origins`; по умолчанию список пуст,
  и любой запрос из браузера получает `403`. MCP-клиенты (Claude Code, Cursor, `mcp-remote`) `Origin` не присылают.
  Для MCP Inspector: `VKTEAMS_ALLOWED_ORIGINS=http://localhost:6274`.
- **Токен** (необязательно): если задан `VKTEAMS_ACCESS_TOKEN`, каждый запрос должен нести
  `Authorization: Bearer <токен>`. Нужен, если машиной пользуются другие люди или порт опубликован не только
  на `127.0.0.1` — проверка `Host` прямое сетевое подключение не останавливает. Без токена при прослушивании
  не-loopback адреса (в Docker всегда) сервер пишет предупреждение в лог.

  ```bash
  echo "VKTEAMS_ACCESS_TOKEN=$(openssl rand -hex 32)" >> .env && docker compose up -d
  claude mcp add --transport http --scope user vk-teams http://127.0.0.1:8765/mcp \
      --header "Authorization: Bearer <токен из .env>"
  curl -H "Authorization: Bearer <токен>" http://127.0.0.1:8765/auth/status
  ```

Контейнер в `docker-compose.yml` запускается от непривилегированного пользователя, с read-only файловой системой
(писать можно только в volume сессии и `/tmp`), без Linux capabilities и с `no-new-privileges`.

## Подключение MCP-клиентов

Транспорт — Streamable HTTP, URL `http://127.0.0.1:8765/mcp`.

**Cursor** (`~/.cursor/mcp.json` или `.cursor/mcp.json` в проекте):

```json
{
  "mcpServers": {
    "vk-teams": {
      "url": "http://127.0.0.1:8765/mcp"
    }
  }
}
```

**Claude Code**:

```bash
claude mcp add --transport http vk-teams http://127.0.0.1:8765/mcp
```

**Claude Desktop / другие клиенты**, которые умеют только stdio, можно подключить через `mcp-remote`:

```json
{
  "mcpServers": {
    "vk-teams": {
      "command": "npx",
      "args": ["-y", "mcp-remote", "http://127.0.0.1:8765/mcp"]
    }
  }
}
```

Сервер должен быть запущен (`docker compose up -d` или `./gradlew bootRun`) и авторизован до подключения клиента.

## MCP Tools

Все даты — ISO 8601. На вход принимаются `2026-11-20T09:00:00+03:00`, `2026-11-20T09:00`
(в зоне `vkteams.zone`) и `2026-11-20` (начало дня). Границы периода включительные.
Идентификаторы сообщений возвращаются строками: они больше 2^53.

Результат каждого инструмента — JSON в текстовом content. Ошибки VK Teams возвращаются как
`isError: true` с текстом вида `SESSION_EXPIRED: ...`, `NOT_AUTHORIZED: ...`, `API_ERROR: ...`, `UNAVAILABLE: ...`.

### `get_chats`

Список чатов пользователя (люди, группы, каналы, боты) с непрочитанными и последним сообщением.
Список берётся из событий `buddylist` и `histDlgState` потока событий — отдельного метода в API нет.

```json
{ "query": "проект" }
```

Ответ:

```json
[
  {
    "chatId": "123456@chat.agent",
    "title": "Проект Альфа",
    "kind": "group",
    "unread": 3,
    "lastMessageAt": "2026-11-20T18:05:11+03:00",
    "lastMessageFrom": "Анна Смирнова",
    "lastMessageText": "срок перенесли"
  }
]
```

`kind`: `person` (email), `group` / `channel` (`<n>@chat.agent`), `bot` (id без `@`).

### `get_messages`

Сообщения за период. С `chatId` — история одного чата, без него — обход всех чатов, у которых была
активность в периоде. Результат группируется по чатам (чаты в порядке id), внутри чата — от новых к старым.

```json
{ "from": "2026-11-20", "to": "2026-11-21T23:59:59", "chatId": "123456@chat.agent", "limit": 50 }
```

Ответ:

```json
{
  "items": [
    {
      "id": "7700000000000000301",
      "chatId": "123456@chat.agent",
      "chatTitle": "Проект Альфа",
      "at": "2026-11-20T18:05:11+03:00",
      "fromId": "anna@example.com",
      "fromName": "Анна Смирнова",
      "outgoing": false,
      "text": "срок перенесли",
      "mentions": ["user@example.com"],
      "replyToMessageId": "7700000000000000299",
      "replyToSenderId": "user@example.com",
      "forwarded": false,
      "event": false,
      "files": [{ "id": "0d3a...", "name": "план.pdf", "size": "10240", "mime": "application/pdf" }]
    }
  ],
  "nextCursor": "123456@chat.agent|7700000000000000301"
}
```

Пагинация: передайте `nextCursor` в параметр `cursor` следующего вызова. Курсор — `<chatId>|<msgId>`:
следующая страница продолжает этот чат ниже указанного сообщения и затем переходит к следующим чатам.
`getHistory` не умеет фильтровать по времени, поэтому сервер листает историю от новых сообщений к старым,
пока не дойдёт до начала периода.

### `get_mentions`

Сообщения других людей за период, в которых упомянут текущий пользователь: VK Teams записывает упоминания
в поле `mentions` сообщения; дополнительно проверяется `@[<email>]` в тексте. Обходит все чаты с активностью
в периоде; параметры и формат ответа как у `get_messages`.

```json
{ "from": "2026-11-17", "to": "2026-11-21" }
```

### `get_replies`

Сообщения других людей за период, которые отвечают (цитируют) на сообщение текущего пользователя:
у сообщения есть часть `quote` с `sn` текущего пользователя. Пересылки (`forward`) не считаются.

```json
{ "from": "2026-11-17", "to": "2026-11-21" }
```

### `get_calls`

**Не поддерживается клиентским API.** В изученном API VK Teams нет метода истории звонков
(входящие/исходящие/пропущенные, длительность); единственный метод, связанный со звонками, —
создание ссылки на конференцию (`conference/create`), а методы `okcalls/*` на сервере не маршрутизируются.
Инструмент оставлен для явности и всегда отвечает:

```json
{ "supported": false, "calls": [], "note": "The VK Teams client API exposes no call history ..." }
```

### `search_messages`

Серверный полнотекстовый поиск (`searchOneDialog` / `searchAllDialogs`, `filter: {keyword}`) с фильтром
по периоду на стороне сервера MCP.

```json
{ "query": "бюджет", "from": "2026-11-01", "to": "2026-11-30", "chatId": "123456@chat.agent", "limit": 20 }
```

Ответ — как у `get_messages`; `nextCursor` — курсор поиска VK Teams (`cursorOne` / `cursorAll`).
Поиск по всем чатам возвращает страницу по чатам, а не по сообщениям; фильтр по дате отбрасывает
результаты вне периода уже после получения страницы, поэтому страница может оказаться короче `limit`
или пустой при непустом `nextCursor`.

## Известные ограничения клиентского API VK Teams

- API недокументирован; поведение проверено на on-premise сервере api v139 (референсный репозиторий)
  и на публичном облаке VK WorkSpace api v150 (этот проект). Другие версии могут отличаться.
- **История звонков недоступна** — `get_calls` всегда отвечает `supported: false`.
- **Нет выборки по времени**: `getHistory` принимает только `fromMsgId`/`count`, поэтому «сообщения за период»
  — это обход истории от новых к старым до начала периода. Для длинных периодов и многих чатов это много запросов;
  параллелизм ограничен `max-concurrent-requests`.
- **Нет серверных фильтров упоминаний и ответов**: `get_mentions` и `get_replies` — это тот же обход истории
  с фильтром на стороне MCP-сервера.
- Список чатов приходит только через поток событий (`fetchEvents`), а не методом API. Чат один-на-один
  появляется в списке только когда в нём есть история и только через состояние диалога (`histDlgState`).
  Повтор потока со старой позиции отдаёт лишь часть состояний, поэтому сервер раз в 10 минут (не чаще: чаще
  `startSession` упирается в лимит `430`) открывает новую сессию и читает полный снимок, а все снимки сливает
  с уже известными чатами. Список кэшируется на 2 минуты; параллельные вызовы читают поток один раз.
- Лимит VK Teams на `startSession` (`430 Ratelimit`) — временная ошибка (`UNAVAILABLE`), сессия при этом
  не помечается истёкшей; параллельные продления сессии объединяются в одно.
- При обходе всех чатов чат, который VK Teams не отдаёт (`not found`), пропускается, а не роняет весь запрос.
- `aimsid` протухает; продление идёт по долгоживущему токену. Отзыв токена на сервере (например, завершение
  сессии из клиента VK Teams) требует повторной авторизации по коду.
- Ошибки VK Teams приходят как HTTP 200 со статусом внутри (`status.code` 200xx — успех, 40200 — токен,
  50000 — ошибка сервера). Коды 429/5xx и сетевые ошибки возвращаются как `UNAVAILABLE`.
- Черновики, реакции, опросы, вложения как файлы и прочие сущности сверх текста сообщений не читаются.

## Структура

- `VkTeamsProperties` — настройки `vkteams.*`.
- `VkTeamsAuthClient` — `myteam-config.json`, `clientLogin` (OTP на email), подписанный `startSession`.
- `VkTeamsSessionProvider` — сессия в памяти и в JSON-файле, продление, пометка истечения.
- `VkTeamsClient` — `rapi/*` и снимок потока событий, повтор при истёкшем `aimsid`.
- `VkTeamsMcpTools` — MCP-инструменты.
- `AuthController` — `POST /auth/request-code`, `POST /auth/confirm-code`, `GET /auth/status`.
- `LocalRequestGuard` — проверка `Host`, `Origin` и необязательного Bearer-токена для всех HTTP-запросов.
- `SingleFlight` — объединяет параллельные одинаковые операции (продление сессии, чтение списка чатов).

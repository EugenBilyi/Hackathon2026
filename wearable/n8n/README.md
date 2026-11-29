# n8n orchestration

Архитектурное решение: [ADR 0040](../docs/adr/0040-n8n-orchestration-scaffold.md). Текущая загрузка конфигурации: [ADR 0041](../docs/adr/0041-n8n-env-configuration.md).

Отдельный блок для подключения одного n8n-сервера через профиль `demo` и будущих потоков обработки текста. Профиль `local` удалён согласно [ADR 0042](../docs/adr/0042-single-n8n-server.md). Статус: **скелет, не готовый production pipeline**. Клиент уже умеет проверять Public API и явно отправлять подписанный webhook. Автоматическая отправка из backend, доставка с повторами, проверка подписи на сервере, LLM, RAG и callback пока не реализованы.

## Файлы

- [servers.json](servers.json) — общая конфигурация в Git: ссылки `${N8N_DEMO_BASE_URL}` на адреса и имена переменных с секретами. Реальные значения здесь не хранить. [servers.example.json](servers.example.json) — такой же шаблон структуры.
- [.env.example](.env.example) — шаблон адресов и секретов. Клиент автоматически читает соседний `.env` при `N8nServer.load`; сам пример не загружается.
- [Клиент](../backend/wearable_backend/orchestration/n8n.py) — HTTPS, таймаут, API key, HMAC-SHA256; без новых зависимостей.
- [flows](flows/) — неактивные импортируемые заготовки; после webhook они намеренно завершаются ошибкой TODO.
- [payloads](payloads/) — синтетические запросы, без аудио и реальных записей.

## Где взять недостающие данные

| Данные | Где найти / что сделать |
| --- | --- |
| `base_url` сервера | Адрес редактора n8n из браузера либо HTTPS-адрес у администратора сервера. Не включать `/workflow/...` или `/api/v1`. Если n8n расположен в подпути, сохранить этот подпуть. Адрес должен быть доступен с backend; localhost другого компьютера не подходит. |
| API key | n8n → Settings → n8n API → Create an API key. Название пункта зависит от версии. Дать право чтения workflows для проверки. Если пункта нет, уточнить доступность Public API для вашей версии/тарифа и права аккаунта. Ключ нужен для управления/API-проверки, а не для запуска webhook. |
| `transcript_webhook_url`, `ask_webhook_url`, `export_webhook_url` | В соответствующем workflow открыть узел Webhook и скопировать **Production URL** целиком. Он может отличаться по хосту от адреса редактора. Production URL работает после публикации/активации workflow (зависит от версии n8n). Test URL работает только во время Listen for test event. |
| `*_WEBHOOK_SECRET` | Создать отдельный случайный секрет для каждого сервера в менеджере паролей (не менее 32 случайных байт). Один и тот же секрет установить в окружении backend и в проверяющем шлюзе/n8n. Это наш HMAC-секрет, n8n не выдаёт его автоматически. |
| Google Tasks / Calendar / Slack | Свои учётные записи: в n8n создать Credentials типов Google Tasks OAuth2, Google Calendar OAuth2 и Slack API, выполнить вход. Идентификаторы списка задач, календаря и канала положить в Variables (см. раздел «Поток export»). |
| HTTPS, DNS, VPN, порт | Получить у администратора n8n: сертификат, доступный с backend домен, необходимость VPN/туннеля, настройки reverse proxy. Клиент проверяет TLS и не следует редиректам. |
| LLM и embeddings | У администратора вычислительного сервера запросить OpenAI-compatible base URL, API key, идентификаторы моделей, размерность embeddings и способ доступа через VPN. Внести в credentials будущих узлов n8n. |
| RAG PostgreSQL | У администратора БД запросить host, port, database, user, password, SSL mode и подтверждение pgvector. Схема и политика хранения ещё должны быть согласованы. |
| Callback backend | По плану это `POST /jobs/{id}/enrichment`, но endpoint и его аутентификация **ещё не реализованы**. Не использовать телефонный токен как серверный секрет. |

Официальные справки: [API authentication](https://docs.n8n.io/api/authentication/), [Webhook node](https://docs.n8n.io/integrations/builtin/core-nodes/n8n-nodes-base.webhook/), [import/export workflows](https://docs.n8n.io/workflows/export-import/).

## Настройка и проверка соединения

Заполнить локальный `.env` рядом с [servers.json](servers.json), используя [.env.example](.env.example). Если `.env` уже существует, дополнять его, не перезаписывая сохранённый секрет. Для `demo` нужны:

```dotenv
N8N_DEMO_BASE_URL=https://your-n8n-host.example
N8N_DEMO_ASK_WEBHOOK_URL=https://your-n8n-host.example/webhook/wearable-ask
N8N_DEMO_TRANSCRIPT_WEBHOOK_URL=https://your-n8n-host.example/webhook/wearable-process-transcript
N8N_DEMO_EXPORT_WEBHOOK_URL=https://your-n8n-host.example/webhook/wearable-export
N8N_DEMO_API_KEY=your-api-key
N8N_DEMO_WEBHOOK_SECRET=your-existing-shared-secret
```

Демо-инсталляция для этого проекта — n8n Cloud `https://yahorkrylou.app.n8n.cloud/`, поток `export` доступен по `https://yahorkrylou.app.n8n.cloud/webhook/wearable-export` (решение и обоснование: [ADR 0045](../docs/adr/0045-n8n-export-to-external-services.md)). Хост — это конфигурация инсталляции: в Git адрес не хранится, он живёт в игнорируемом `.env`.

Адреса выше — примеры; копировать реальные webhook URL из n8n. Используется только профиль `demo` и переменные `N8N_DEMO_*`. Base URL обязателен, webhook URL можно оставить пустыми до подключения нужного потока. API key нужен только для API-проверки, общий секрет — для отправки webhook.

Формат `.env`: одна пара `KEY=value` на строку, пустые строки и комментарии отдельной строкой с `#`; допускаются одинарные/двойные кавычки вокруг значения. Нет многострочных значений, `export`, раскрытия переменных, escape-последовательностей или комментариев после значения. Символы `=` и `#` внутри значения сохраняются. Дубли ключей и некорректные строки вызывают ошибку без вывода содержимого.

Переменные окружения процесса имеют приоритет над `.env`, даже если пустые. Загрузка не меняет глобальное окружение; значения сохраняются в экземпляре конфигурации. После изменения `.env` нужно заново вызвать `N8nServer.load` или перезапустить клиент. Путь `.env` определяется относительно JSON, а не текущего каталога. Старый [backend/n8n.env.example](../backend/n8n.env.example) не загружается.

Проверка из корня репозитория в PowerShell:

```powershell
& ./.venv/Scripts/python.exe -m wearable_backend.orchestration.n8n --config wearable/n8n/servers.json --server demo
```

Команда предполагает установленный backend (`pip install -e ./wearable/backend`) в окружении Python 3.11+. Используйте путь к своему интерпретатору. `.env` исключён из Git, а JSON содержит только ссылки на переменные и общие настройки.

Ожидаемый результат: `n8n API HTTP 200`. `401/403` — проверить ключ, срок действия и права; `404` — base URL, подпуть и доступность Public API; TLS/DNS/timeout — сертификат, адрес, VPN и reverse proxy. Успех API-проверки не означает, что webhook настроен.

## Заготовки workflow и подпись

Секрет автоматически берётся из `.env` при загрузке конфигурации. Тот же секрет нужно настроить на принимающей стороне при реализации проверки HMAC.

Импортировать JSON через меню workflow → Import from File. Заготовки `process-transcript` и `ask` выключены и содержат Webhook → Stop And Error; **не активировать их для реальных данных до реализации проверки HMAC**. Шаблоны отключают сохранение execution data, но настройки хранения вашей инсталляции и логирование reverse proxy нужно проверить отдельно.

Договор подписи: `X-Wearable-Timestamp` — Unix seconds; `X-Wearable-Signature` — `sha256=<hex>`, где hex = HMAC-SHA256(secret, ASCII(timestamp) + `.` + исходные байты UTF-8 JSON). Получатель должен проверять именно исходное тело, а не повторно сериализованный объект, сравнивать подпись за постоянное время и отклонять timestamp вне окна ±300 секунд. В n8n потребуется Raw Body и подходящий проверяющий узел либо отдельный шлюз. Встроенная Header Auth сама по себе такую подпись не проверяет. Готовая реализация этой проверки — в потоке [export](flows/export.json), см. следующий раздел.

После проверки подписи и схемы запроса добавить дедупликацию по `event_id` для транскрипта. При повторах сохранять тот же event_id и генерировать новую подпись с новым timestamp. Для Ask авторизация и ограничение доступных пользователю сессий должны определяться доверенным backend, а не произвольным `session_ids` из запроса.

Отправка после реализации принимающей стороны (пример Python, не выполняется автоматически):

```python
import json
from pathlib import Path
from wearable_backend.orchestration.n8n import N8nClient, N8nServer

client = N8nClient(N8nServer.load("wearable/n8n/servers.json", "demo"))
payload = json.loads(Path("wearable/n8n/payloads/transcript.example.json").read_text(encoding="utf-8"))
response = client.send("transcript", payload)
```

## Поток export: задачи, списки и встречи во внешний сервис

[export.json](flows/export.json) — рабочий поток (не заготовка). Он принимает подписанный запрос, проверяет подпись и схему, отбрасывает повторы и отправляет данные в Google Tasks, Google Calendar или Slack. Решение и обоснование: [ADR 0045](../docs/adr/0045-n8n-export-to-external-services.md).

Состав: `Webhook` → `Verify signature` → `Validate schema` → `Deduplicate` → `Route by target` → (`Google Tasks - create task` | `Google Calendar - create event` | `Slack - post message`) → `Build response` → `Respond`.

### Запрос

Пример: [payloads/export.example.json](payloads/export.example.json) (синтетические данные, реальных записей нет).

```json
{
  "event_id": "uuid, стабилен при повторах",
  "session_id": "uuid записи",
  "target": "todo | calendar | slack",
  "kind": "list | tasks | event",
  "title": "Работы по автомобилю",
  "language": "ru",
  "items": [
    {"text": "Поменять воздушный фильтр", "owner": null, "due_text": "до четверга", "due_iso": "2026-12-03"}
  ],
  "event": null
}
```

- `items` — 1–100 элементов для `kind: list | tasks`; `event` тогда `null`.
- `event` — `{title, start, end}` для `kind: event`, и только вместе с `target: calendar`; `items` тогда не используется.
- `due_iso` необязателен: PERUN пока отдаёт срок только текстом (`due_text`), поэтому дата в Google Tasks появляется лишь при заполненном `due_iso`.
- `owner` и `due_text` уходят в Google Tasks в поле notes; Slack получает готовый текст списка.

Ответы:

| Код | Тело | Когда |
| --- | --- | --- |
| 200 | `{"status":"sent","target":"…","link":"…"\|null}` | Отправлено. `link` — ссылка на созданный объект, если сервис её вернул; для `todo` и `slack` это `null`. |
| 400 | `{"status":"error","error":"invalid_schema","detail":"items[1].text"}` | Схема не прошла. `detail` — имя поля, без значения. |
| 401 | `{"status":"error","error":"signature_missing\|signature_malformed\|signature_mismatch\|timestamp_invalid\|timestamp_expired"}` | Запрос не наш. |
| 409 | `{"status":"error","error":"in_progress"}` | Такой `event_id` ещё отправляется. |
| 500 | `{"status":"error","error":"upstream_failed","target":"…"}` | Внешний сервис отказал или не ответил. Текст ошибки сервиса не возвращается и не логируется. |

Отличие от исходной формулировки: **502 заменён на 500**. На n8n Cloud ответы со статусом 502 и 504 перехватывает Cloudflare и подменяет тело своей HTML-страницей, поэтому «тип ошибки без содержимого» с этими кодами недостижим. 400, 401, 409, 424, 500 и 503 проходят без изменений.

### Подключение сервисов

Поток импортируется выключенным и без учётных записей. Порядок:

1. **Credentials.** n8n → Credentials → Create new: `Google Tasks OAuth2 API`, `Google Calendar OAuth2 API` и `Slack API`. Для Google — свой OAuth client (Client ID/Secret) и вход в аккаунт; для Slack — токен бота с правом `chat:write` и приглашение бота в канал. Токены и пароли хранятся только в Credentials n8n и в репозиторий не попадают. В узлах `Google Tasks - create task`, `Google Calendar - create event`, `Slack - post message` выбрать эти Credentials.
2. **Variables.** n8n → Overview → Variables (если раздел недоступен на тарифе — использовать значения в узлах вручную и не коммитить их):

   | Переменная | Значение |
   | --- | --- |
   | `WEARABLE_WEBHOOK_SECRET` | тот же секрет, что `N8N_DEMO_WEBHOOK_SECRET` в `.env` бэкенда |
   | `WEARABLE_GOOGLE_TASK_LIST_ID` | id списка Google Tasks (`@default` — список по умолчанию) |
   | `WEARABLE_GOOGLE_CALENDAR_ID` | id календаря (`primary` — основной) |
   | `WEARABLE_SLACK_CHANNEL_ID` | id канала Slack (`C…`) |

   Секрет короче 16 символов или отсутствующая переменная дают `500 secret_not_configured`: поток не начнёт принимать запросы с пустым ключом.
3. **Активация.** Без Credentials n8n не публикует поток. После подключения Credentials включить поток и скопировать Production URL узла Webhook в `N8N_DEMO_EXPORT_WEBHOOK_URL`. Новый webhook начинает отвечать через несколько секунд после активации; `404` сразу после включения означает «ещё не зарегистрирован».

### Проверка

Отправка синтетического запроса из корня репозитория:

```powershell
& ./.venv/Scripts/python.exe -c "import json,sys; from pathlib import Path; sys.path.insert(0, 'wearable/backend'); from wearable_backend.orchestration.n8n import N8nClient, N8nServer; c = N8nClient(N8nServer.load('wearable/n8n/servers.json', 'demo')); print(c.send('export', json.loads(Path('wearable/n8n/payloads/export.example.json').read_text(encoding='utf-8'))).decode())"
```

Ожидаемо: `{"status":"sent","target":"todo","link":null}` и три задачи в списке Google Tasks. Повторный запуск с тем же `event_id` вернёт тот же ответ и **не создаст новых задач**: результат сохраняется до ответа, и повтор читает его, не вызывая сервис.

Негативные проверки подписи и времени (сохранить как `%TEMP%\export_negative.py` и запустить из корня репозитория):

```python
import hashlib, hmac, json, sys, time, urllib.error, urllib.request
from pathlib import Path

sys.path.insert(0, "wearable/backend")
from wearable_backend.orchestration.n8n import N8nServer

server = N8nServer.load("wearable/n8n/servers.json", "demo")
body = json.dumps(
    {"event_id": "11111111-1111-4111-8111-111111111111", "target": "todo",
     "kind": "tasks", "items": [{"text": "synthetic"}]},
    ensure_ascii=False, separators=(",", ":"),
).encode("utf-8")
secret = server.secret(server.webhook_secret_env).encode("utf-8")


def send(timestamp: str, key: bytes) -> None:
    signature = hmac.new(key, timestamp.encode("ascii") + b"." + body, hashlib.sha256).hexdigest()
    request = urllib.request.Request(
        server.export_webhook_url, data=body, method="POST",
        headers={"Content-Type": "application/json", "X-Wearable-Timestamp": timestamp,
                 "X-Wearable-Signature": "sha256=" + signature},
    )
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            print(response.status, response.read().decode("utf-8"))
    except urllib.error.HTTPError as error:
        print(error.code, error.read().decode("utf-8"))


send(str(int(time.time())), b"wrong-secret-wrong-secret")   # 401 signature_mismatch
send(str(int(time.time()) - 3600), secret)                  # 401 timestamp_expired
```

Запрос с неизвестным `target` (например `telegram`) или с пустым `items` даёт `400 invalid_schema` с `detail`. Запрос без заголовков `X-Wearable-*` — `401 signature_missing`. Запрос с верной подписью, но с непроходящей схемой (пустой `items[1].text`) — `400` с `detail: "items[1].text"`.

После успешной отправки проверить, что данные не сохранены: n8n → Overview → Executions; при настройках потока список остаётся пустым. Дополнительно на уровне инсталляции задать `EXECUTIONS_DATA_PRUNE=true` и `EXECUTIONS_DATA_MAX_AGE` (часы) — настройки потока предотвращают запись новых payload’ов, но не удаляют уже существующие и не управляют сроком хранения на сервере.

### Приватность и ограничения

- В потоке отключены `saveDataSuccessExecution`, `saveDataErrorExecution`, `saveManualExecutions` и `saveExecutionProgress` — текст задач, summary и время встреч не сохраняются в execution data.
- Поток не пишет собственных логов. Если логирование добавляется, допустимы только `event_id`, `target`, количество задач и время.
- Slack публикуется с `includeLinkToWorkflow: false`, иначе к сообщению добавляется постоянная ссылка на workflow и его id утекает в сторонний сервис.
- Дедупликация живёт в static data конкретного workflow и **теряется при повторном импорте** (импорт заменяет workflow). После переимпорта повтор с тем же `event_id` отправит данные заново.
- `todo` создаёт задачи по одной на элемент: при частичном сбое ответ будет `500 upstream_failed`, хотя часть задач уже создана. Повтор безопасен (результат записан), но частичное состояние он не исправляет.
- Google-учётные данные не могут лежать в репозитории, поэтому свежий импорт всегда нерабочий до подключения своих Credentials и Variables.

## Следующие точки реализации

1. `process-transcript`: проверка подписи/схемы → дедупликация → chunks → summary/action items/tags → embeddings → RAG upsert → callback.
2. `ask`: проверка подписи/схемы и прав → retrieval → LLM → ответ с session IDs и таймкодами.
3. После [JobRunner._run](../backend/wearable_backend/stt.py) и успешного `store.complete` записывать событие в durable outbox. Отправлять отдельным worker с ограниченными повторами/backoff. Синхронный клиент не подключён к STT: ошибки n8n не должны менять статус готового транскрипта.
4. Текущий STT возвращает общий текст: пример `segments` содержит таймкоды аудиосегментов, не привязку отдельных фрагментов текста. Для качественных RAG-цитат нужен расширенный STT-контракт.
5. Реализовать callback, статусы enrichment и политику хранения согласно [плану](../docs/ROADMAP.md). Пока запускать только синтетические payloads.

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
| `transcript_webhook_url`, `ask_webhook_url` | В соответствующем workflow открыть узел Webhook и скопировать **Production URL** целиком. Он может отличаться по хосту от адреса редактора. Production URL работает после публикации/активации workflow (зависит от версии n8n). Test URL работает только во время Listen for test event. |
| `*_WEBHOOK_SECRET` | Создать отдельный случайный секрет для каждого сервера в менеджере паролей (не менее 32 случайных байт). Один и тот же секрет установить в окружении backend и в проверяющем шлюзе/n8n. Это наш HMAC-секрет, n8n не выдаёт его автоматически. |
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
N8N_DEMO_API_KEY=your-api-key
N8N_DEMO_WEBHOOK_SECRET=your-existing-shared-secret
```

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

Импортировать JSON через меню workflow → Import from File. Обе заготовки выключены и содержат Webhook → Stop And Error. **Не активировать для реальных данных до реализации проверки HMAC**. Шаблоны отключают сохранение execution data, но настройки хранения вашей инсталляции и логирование reverse proxy нужно проверить отдельно.

Договор подписи: `X-Wearable-Timestamp` — Unix seconds; `X-Wearable-Signature` — `sha256=<hex>`, где hex = HMAC-SHA256(secret, ASCII(timestamp) + `.` + исходные байты UTF-8 JSON). Получатель должен проверять именно исходное тело, а не повторно сериализованный объект, сравнивать подпись за постоянное время и отклонять timestamp вне окна ±300 секунд. В n8n потребуется Raw Body и подходящий проверяющий узел либо отдельный шлюз. Встроенная Header Auth сама по себе такую подпись не проверяет.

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

## Следующие точки реализации

1. `process-transcript`: проверка подписи/схемы → дедупликация → chunks → summary/action items/tags → embeddings → RAG upsert → callback.
2. `ask`: проверка подписи/схемы и прав → retrieval → LLM → ответ с session IDs и таймкодами.
3. После [JobRunner._run](../backend/wearable_backend/stt.py) и успешного `store.complete` записывать событие в durable outbox. Отправлять отдельным worker с ограниченными повторами/backoff. Синхронный клиент не подключён к STT: ошибки n8n не должны менять статус готового транскрипта.
4. Текущий STT возвращает общий текст: пример `segments` содержит таймкоды аудиосегментов, не привязку отдельных фрагментов текста. Для качественных RAG-цитат нужен расширенный STT-контракт.
5. Реализовать callback, статусы enrichment и политику хранения согласно [плану](../docs/ROADMAP.md). Пока запускать только синтетические payloads.

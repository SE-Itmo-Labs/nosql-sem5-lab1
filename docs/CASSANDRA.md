# Cassandra и Cassidy для лабораторной № 3

Compose запускает три узла Cassandra 5.0.9 с отдельными томами. После
готовности узлов `cassandra-init` создаёт keyspace `lab3` с
`NetworkTopologyStrategy` и RF=3 для `datacenter1`. Повторный запуск сохраняет
существующий keyspace. CQL-порты доступны внутри сети Compose.

Узлы Cassandra имеют постоянные IP в сети Compose. Значения по умолчанию
`172.22.0.2`, `172.22.0.3` и `172.22.0.4` соответствуют адресам существующего
локального кластера. Остальные сервисы получают адреса из отдельного диапазона.
Для применения этой настройки к уже созданной сети выполните `docker compose
--env-file credentials.env --profile tools down`, затем `up -d --no-build`
с теми же параметрами. Команда `down` без `--volumes` сохраняет именованные тома.

## Запуск и проверка

Эти команды запускают Cassandra с веб-клиентом и показывают состояние узлов.

```bash
docker compose --env-file credentials.env up -d --build cassidy
docker compose --env-file credentials.env exec cassandra-1 nodetool status lab3
```

Ожидаются три узла со статусом `UN` в `datacenter1`. Cassidy собирается из
закреплённой ревизии для архитектуры Docker-хоста, включая ARM64. Веб-клиент
входит в профиль `tools`. Адрес по умолчанию — `http://localhost:8082`.
Переменная `CASSIDY_PORT` задаёт другой порт на хосте.

При первом запуске одноразовый токен появится в журнале Cassidy.

```bash
docker compose --env-file credentials.env logs cassidy
```

Открой `http://localhost:8082/first-run`, введи токен и создай администратора
Cassidy. В **Connections → New connection** сохрани профиль со следующими
параметрами.

| Поле | Значение |
| --- | --- |
| Имя | `Lab 3` |
| Contact points | `cassandra-1`, `cassandra-2`, `cassandra-3` |
| Port | `9042` |
| Local datacenter | `datacenter1` |
| Default keyspace | `lab3` |
| Cassandra auth и TLS | Выключены |

Нажми **Test connection**, сохрани профиль и открой `lab3` в дереве схемы.
Настройки подключений и учётная запись Cassidy сохраняются в томе
`cassidy_data`. Этот запрос показывает настройки репликации `lab3`.

```sql
SELECT replication FROM system_schema.keyspaces WHERE keyspace_name = 'lab3';
```

По умолчанию каждый узел получает 512 МБ Java heap и лимит 256 МБ для прямых
буферов. Значения можно переопределить через `CASSANDRA_HEAP_SIZE` и
`CASSANDRA_DIRECT_MEMORY_SIZE`. Общий расход контейнеров показывает `docker stats`.

## История уведомлений

Изменения уведомлений записываются в `notification_audit_outbox` в той же
MongoDB-транзакции, что и уведомление. Фоновый обработчик доставляет создание,
первое прочтение, применение правила и удаление в таблицу Cassandra
`lab3.notification_events_by_notification`. Таблица создаётся при первой доставке.
Её схема и ключ описаны аннотациями Spring Data Cassandra в `NotificationAuditEvent`,
а создание таблицы и запись событий выполняет `CassandraAdminTemplate`.
События очереди представлены типом `NotificationAuditOutbox`, а их виды —
перечислением `NotificationAuditType`. Имя таблицы берётся из метаданных сущности.
Общий модуль `audit` управляет подключением и повторной доставкой через интерфейс
`AuditDelivery`. Модуль уведомлений предоставляет реализацию этого интерфейса,
свою очередь и Cassandra-модель. Другие предметные модули могут подключить свои
реализации с собственными схемами и очередями.
Повтор использует исходные ID и время события. При недоступности Cassandra
события остаются в MongoDB и обрабатываются после восстановления соединения.

В Compose приложение подключается к трём узлам по внутренней сети. Для запуска
вне Compose задаются `spring.cassandra.contact-points`,
`spring.cassandra.local-datacenter` и `spring.cassandra.keyspace-name`.
Запись выполняется с уровнем согласованности `QUORUM`.

## Распределение событий по типу

Для второй проекции используется `notification_events_by_type`. Ключ партиции
состоит из `event_type`, `generation` и `bucket_id`. Внутри партиции события
отсортированы по убыванию `occurred_at` и возрастанию `event_id`.

Для каждого типа MongoDB выдаёт отдельную последовательность с нуля. Четыре
бакета заполняются по кругу. Для номера `sequence` значение `bucket_id` равно
`sequence % 4`, а `generation` равно `sequence / 400000`. Таким образом каждая
партиция содержит до 100 000 событий. Число бакетов фиксировано в коде.

Назначение номера и увеличение счётчика выполняются в одной MongoDB-транзакции.
Номер сохраняется в outbox до записи в Cassandra и используется при повторной
доставке. Подтверждение доставки записывается после обеих проекций. Ранее
доставленные записи outbox без номера получают его и доставляются повторно.
Поиск событий за период и каталог бакетов ещё предстоит реализовать.

# nosql-sem5-lab1

Lab3, NoSQL. Снагин Станислав, Александрова Милана

Варик `976`

Продолжить разработку приложения из лабораторных работ №1 и №2. Существующие CRUD API и ранее подключённые хранилища должны продолжать работать.

Добавить wide-column систему хранения: Apache Cassandra.
Дополнительные параметры

- хранимые события: история изменения основных объектов;
- обязательный запрос: события заданного типа за период;
- размер временного бакета: 100 000 событий;
- сценарий согласованности: сравнение ONE и ALL;
- эксперимент с отказом: потеря доступного кворума;
- исследуемый механизм: размер partition и возникновение hot partition.

Требования к программе

- Сохранить функциональность первых двух лабораторных и записывать назначенные события в новую систему.
- Развернуть кластер минимум из трёх узлов с replication factor 3.
- Спроектировать таблицы от запросов, обосновать partition key, clustering columns и применить назначенное бакетирование.
- Реализовать запись событий и их чтение с сортировкой и пагинацией, включая обязательный запрос варианта.
- Создать отдельные денормализованные таблицы минимум для трёх запросов; использование ALLOW FILTERING запрещено.
- Выполнить назначенный эксперимент с уровнями согласованности и сравнить доступность и задержку операций.
- Провести назначенный эксперимент с отказом узла и исследовать указанный внутренний механизм.
- Провести нагрузочный эксперимент, зафиксировав throughput, среднюю задержку и p95.


## Быстрый запуск

```bash
cp credentials.env.example credentials.env
# Для локальных тестовых пользователей и афиши при необходимости задайте:
# APP_DATA_INITIALIZER_ENABLED=true
./gradlew clean build
docker compose --env-file credentials.env up -d --build
```

## Проверить MongoDB

```bash
docker compose --env-file credentials.env exec mongodb mongosh somedb_mongo
```

## Cassandra и Cassidy

Compose поднимает три узла Cassandra и создаёт `lab3` с RF=3 в `datacenter1`.

1. Запусти Cassidy и Cassandra.

   ```bash
   docker compose --env-file credentials.env up -d --build cassidy
   ```

2. Открой [Cassidy](http://localhost:8082). При первом входе перейди на
   [страницу настройки](http://localhost:8082/first-run), возьми одноразовый токен
   из журнала и создай администратора Cassidy.

   ```bash
   docker compose --env-file credentials.env logs cassidy
   ```

3. В **Connections → New connection** добавь `cassandra-1`, `cassandra-2` и
   `cassandra-3` в **Contact points**. Укажи порт `9042`, дата-центр `datacenter1`
   и keyspace `lab3`. Авторизацию Cassandra и TLS оставь выключенными.
   Нажми **Test connection**, сохрани профиль и открой `lab3` в дереве схемы.

Профиль подключения сохраняется между перезапусками.
[Проверка кластера Cassandra](docs/CASSANDRA.md)

## Composs

```bash
mongodb://mongodb:27017/somedb_mongo?replicaSet=rs0
```

## Попасть в Redis

Compose добавляет к имени контейнера имя проекта. Для подключения используй
имя сервиса `redis-db`, `redis-replica-1` или `redis-replica-2`.

```bash
docker compose --env-file credentials.env exec redis-db redis-cli
```

После запуска:

- API: <http://localhost:16767>
- Swagger UI: <http://localhost:16767/swagger-ui/index.html>
- OpenAPI JSON: <http://localhost:16767/v3/api-docs>

Тестовые пользователи создаются только при
`APP_DATA_INITIALIZER_ENABLED=true`:

- `user` / `12345`;
- `admin` / `12345`.

## Документация

Reddison docs - https://redisson.pro/docs/
Spring docs - https://docs.spring.io/spring-framework/reference/index.html


| Документ | Содержание |
| --- | --- |
| [Запуск и разработка](docs/DEVELOPMENT.md) | JDK 25, Docker, frontend, тесты и ручные проверки |
| [Архитектура backend](docs/BACKEND_ARCHITECTURE.md) | Структура Java-кода, Redis-ключи и реализация сценариев |
| [Архитектура frontend](docs/FRONTEND_ARCHITECTURE.md) | Структура Nuxt-приложения и режимы API |
| [Контракт REST API](docs/API_CONTRACT.md) | Реализованные эндпоинты и примеры JSON |
| [Предметная модель](docs/DOMAIN_MODEL.md) | Владение данными, статусы и правила бронирования |
| [Отчёт](docs/LAB_REPORT.md) | Выполнение требований, эксперимент и выводы |
| [Маршрут защиты](docs/DEMO_SCENARIO.md) | Последовательность демонстрации и ожидаемые результаты |

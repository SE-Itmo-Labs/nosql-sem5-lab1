# nosql-sem5-lab1

Lab1, NoSQL. Снагин Станислав, Александрова Милана 

вар. `689`

Внимание! У разных вариантов разные параметры задания!
Вариант №689

Доработать приложение из лабораторной работы №1. Существующие CRUD API и key-value-хранилище должны продолжать работать.

Добавить MongoDB для постоянного хранения основных объектов.
Дополнительные параметры

- вложенные данные: журнал действий;
- связанная коллекция: правила обработки;
- индексируемый запрос: поиск по связанной сущности и дате изменения;
- аналитический запрос: наиболее часто используемые метки;
- изменение структуры: преобразование одиночной метки в массив меток.

Требования к программе

+ Перенести основные объекты в назначенную документоориентированную систему, сохранив CRUD API первой лабораторной.
+ Реализовать назначенные вложенные данные и связанную коллекцию.
+ Добавить фильтрацию, сортировку, пагинацию и поиск по вложенным полям.
+ Транзакционно изменять связанную сущность и одновременно обновлять вложенные данные.
+ Построить aggregation pipeline для назначенного аналитического запроса.
+ Создать составной индекс и сравнить выполнение запроса через explain.
+ Настроить JSON Schema Validation и выполнить повторяемую миграцию существующих документов.
+ Сохранить key-value-хранилище первой лабораторной и использовать его для кэширования запроса к назначенной системе с TTL и инвалидацией.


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

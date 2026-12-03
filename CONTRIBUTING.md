# Руководство по формированию commits

Данное руководство поможет понять процесс ведения истории изменений.

---

## 📝 Руководство по коммитам (Conventional Commits)

В проекте используется спецификация **[Conventional Commits](https://www.conventionalcommits.org/)**. Это необходимо для:
*   Автоматического семантического версионирования (Semantic Versioning).
*   Автоматической генерации `CHANGELOG.md`.
*   Понимания истории изменений.

### 1. Формат сообщения

Каждое сообщение коммита должно состоять из **заголовка**, **тела** (опционально) и **футера** (опционально):

```text
<type>(<scope>): <description>

[optional body]

[optional footer(s)]
```

*   **type**: Тип изменений (см. таблицу ниже).
*   **scope**: Область изменений (модуль).
*   **description**: Краткое описание (в повелительном наклонении, с маленькой буквы, без точки).

### 2. Допустимые области (Scopes)

В скобках указывайте модуль, который затрагивают ваши изменения:

*   `core`
*   `parser`
*   `converter`
*   `exporter`
*   `manager`
*   `cli`
*   `server`
*   `starter`
*   `testkit`
*   `api` (документация и контракт REST API)
*   `agents` (обвязка агентов: `AGENTS.md`, `.claude/`, `docs/agents/`, `dev/agent/`)
*   `deps` (зависимости)
*   `ci` (CI/CD пайплайны)
*   `release` (релизные процессы)

### 3. Типы коммитов и версионирование

| Тип | Значение | Влияние на версию | Пример заголовка |
| :--- | :--- | :--- | :--- |
| **feat** | Новая функциональность | 🚀 **MINOR** | `feat(parser): add regex support` |
| **fix** | Исправление ошибки | 🐛 **PATCH** | `fix(server): resolve npe in handler` |
| **perf** | Улучшение производительности | ⚡ **PATCH** | `perf(core): optimize buffer allocation` |
| **revert** | Откат изменений | ⏪ **PATCH** | `revert: feat(cli): remove debug mode` |
| **refactor** | Рефакторинг кода | ♻️ **PATCH** | `refactor(core): cleanup event model` |
| **docs** | Обновление документации* | 📚 **PATCH*** | `docs(api): update swagger definition` |
| **test** | Добавление/изменение тестов | ❌ Нет релиза | `test(converter): add unit tests` |
| **style** | Правки стиля (пробелы, форматирование) | ❌ Нет релиза | `style: fix checkstyle warnings` |
| **build** | Сборка или внешние зависимости | ❌ Нет релиза | `build(deps): bump log4j version` |
| **ci** | Настройка CI/CD | ❌ Нет релиза | `ci(gitlab): fix docker cache` |
| **chore** | Рутинные задачи | ❌ Нет релиза | `chore: update .gitignore` |

> **\*Примечание:** Правила заданы в конфигурации semantic-release (`releaseRules`). PATCH-релиз инициируют `fix`, `perf`, `revert` и `refactor` — **в любом scope** (в т.ч. `refactor(testkit)`). Для `docs` PATCH-релиз инициируется **только** со scope `api` (`docs(api): ...`); остальные `docs`-коммиты релиз не выпускают, но попадают в CHANGELOG.

### 4. Примеры

#### 💥 Major Release (Breaking Change)
Любое изменение, нарушающее обратную совместимость. Обозначается восклицательным знаком `!` после типа/scope или футером `BREAKING CHANGE`.

```text
feat(core)!: remove deprecated logging methods
```
*или*
```text
feat(api): redesign rest endpoints

BREAKING CHANGE: The /v1/events endpoint has been removed. Use /v2/events instead.
```

#### 🚀 Minor Release (Features)
Добавление новой функциональности без нарушения совместимости.

```text
feat(exporter): add support for ClickHouse destination
```

#### 🐛 Patch Release (Fixes & Perf)
Исправления ошибок и улучшения производительности.

```text
fix(parser): handle empty strings in JSON input
perf(manager): reduce thread contention in queue
```

#### 🛠 No Release (Technical Commits)
Изменения, не требующие выпуска новой версии библиотеки/приложения.

```text
test(parser): add corner case tests for dates
style(server): apply google java format
ci(gitlab): use maven cache in build stage
```

### 5. Памятка разработчика (Best Practices)

1.  **Повелительное наклонение (Imperative Mood)**
    Пишите так, будто отдаете приказ кодовой базе.
    *   ✅ `add feature`, `fix bug`, `change method`
    *   ❌ `added feature`, `fixed bug`, `changes method`

2.  **Регистр и пунктуация**
    *   Описание всегда начинайте с **маленькой буквы**.
    *   **Не ставьте точку** в конце заголовка.

3.  **Атомарность**
    Один коммит — одна логическая задача. Не смешивайте исправление бага (`fix`) и форматирование кода (`style`) в одном коммите.

4.  **Лаконичность**
    Заголовок должен быть **не длиннее 72 символов** (проверяется `commitlint`). Если требуется больше деталей — оставьте пустую строку после заголовка и опишите подробности в теле коммита.

5.  **Ссылки на задачи и трейлеры**
    *   В release notes ссылками становятся только самостоятельные `#<цифры>` (`Closes #149`, `Refs #165`); обозначения `Класс#метод` в теле и заголовке ссылкой не разбираются (см. `.releaserc.cjs`).
    *   Блок footer предназначен только для трейлеров из белого списка (`Closes`, `Refs`, `BREAKING CHANGE`, `Claude-Session`, `Co-Authored-By`, `Signed-off-by`). Не начинайте строки тела с `<Слово>: ` — `commitlint` отклонит их как нераспознанный footer.

---

## 📚 Javadoc

Javadoc в проекте несёт решения, а не декор, поэтому его ссылочная целостность проверяется
сборкой: javac запускается с `-Xdoclint:all,-missing`, и любая битая ссылка — ошибка
компиляции. Отдельной команды нет: `./mvnw compile` проверяет main-исходники, `./mvnw test-compile` —
ещё и тесты. Если IDE компилирует в `target/classes` (JDT/ECJ), Maven может счесть классы
свежими и пропустить компиляцию — тогда `./mvnw clean compile`.

1.  **Каждая `{@link}`, `@see` и `@param` резолвится.**
    Переименовали метод или параметр — обновите javadoc, иначе сборка красная.

2.  **Ссылка на класс модуля ниже по зависимостям — `{@code}`, не `{@link}`.**
    `onec-log-core` не зависит от `onec-log-exporter`, и `{@link}` на `EventLogExporter`
    из core разрешить нечем.

3.  **`@param` — только у методов, конструкторов и record-компонентов.**
    Поле Lombok-класса (`@Value`, `@Data`) описывается в javadoc самого поля.

4.  **В `{@link}` на метод без перегрузок список параметров не перечисляйте.**
    Он уезжает первым при любой правке сигнатуры; `{@link #exportersManager}` достаточно.

5.  **Ссылки на Lombok-геттеры (`{@link Foo#getBar()}`) и теги `@apiNote`/`@implNote` допустимы.**
    javac их видит. javadoc-tool (`maven-javadoc-plugin`) в проекте не применяется:
    он слеп к Lombok и к непубличным членам.

Флаг задан в корневом `pom.xml` (`maven-compiler-plugin`). Модуль, который переопределяет
`<compilerArgs>`, обязан ставить `combine.children="append"`, иначе проверка в нём молча
исчезает — см. `onec-log-cli/pom.xml`.

---

## 💬 Комментарии в коде

Комментарий объясняет **«почему»** (инвариант, неочевидное ограничение среды, порядок блокировок,
причину обходного пути) и ссылается на `ADR-NNNN` или `#<issue>`. Пересказ «что делает код» не
нужен — для этого есть имена методов и типов.

# OBD Optimization — статус реализации

Базовый релиз: 0.9.3. Текущая версия: 0.9.3.1.

## Этап 1 — адаптивный таймаут ELM327 (ATST)

Статус: реализовано, требуются дорожные испытания.

### Изменённые и добавленные файлы

- `app/src/main/java/com/kiamonitor/app/obd/AdaptiveAtstConfig.kt` — ступени ATST, пороги baseline/trial/ошибок.
- `app/src/main/java/com/kiamonitor/app/obd/AdaptiveAtstController.kt` — автомат состояний DISABLED/BASELINE/TRIAL/STABLE/SUSPENDED, покрытие trial, rollback, защита от небезопасного контекста.
- `app/src/main/java/com/kiamonitor/app/obd/Elm327Client.kt` — применение ATST через Mutex, классификация физических транзакций, multi-safe retry на stable, сброс при ручных AT-командах и отключении.
- `app/src/main/java/com/kiamonitor/app/obd/Models.kt` — поле `AdapterInfo.atstMs`.
- `app/src/main/java/com/kiamonitor/app/obd/ObdController.kt` — общий контроллер ATST, публикация подтверждённого значения, признак ручной диагностики.
- `app/src/main/java/com/kiamonitor/app/obd/MonitorEngine.kt` — передача контекста безопасности (прожиг, подозрение, остановка, ручная диагностика).
- `app/src/main/java/com/kiamonitor/app/ui/screens/SettingsScreen.kt` — отображение `ATST: ... мс` около состояния подключения.
- `app/src/test/java/com/kiamonitor/app/obd/AdaptiveAtstControllerTest.kt` — unit-тесты автомата.

### Решения и ограничения

- Multi-PID алгоритм (`MultiPidState`) не изменялся.
- В trial multi-транзакция с неполным ответом не передаётся в `MultiPidState` как штатный результат: контроллер откатывает ATST на stable, клиент повторяет ту же multi-транзакцию и только затем вызывает штатный `MultiPidState.record`.
- Для небезопасного контекста (прожиг, подозрение, остановка/малая скорость, ручная диагностика) trial прекращается с возвратом последней подтверждённой ступени.
- Подтверждённое значение ATST обновляется только после успешной команды `ATST` (OK/prompt). При ошибке команды оптимизация приостанавливается, UI показывает `—`.
- `ATST` по умолчанию включён (`AdaptiveAtstConfig.ENABLED = true`), старт с 200 мс (`ATST 32`).
- Ручные AT-команды, меняющие ATST/ATAT/ATSP/ATZ, сбрасывают эксперимент до нового подключения.

### Проверка

Выполнено:

- `gradlew.bat :app:testDebugUnitTest` — успешно (включая `AdaptiveAtstControllerTest` и `Elm327ClientTest.initializeAppliesAdaptiveAtst32`).
- `gradlew.bat :app:assembleDebug` — успешно.
- `gradlew.bat :app:assembleRelease -x lintVitalAnalyzeRelease -x lintVitalRelease` — успешно.
- APK: `dist/KIA-Monitor-0.9.3.1.apk`.

Примечание: `lintVital` пропущен из-за локальной проблемы окружения lint/JDK; release APK собран и подписан.

### Необходимые дорожные проверки

1. Подключение к ELM327: в логе и настройках должен появиться `ATST: 200 мс`.
2. Наблюдение за переходом 200 → 160 → 128 → 100 → 80 мс только после baseline/trial; проверить отсутствие ложных rollback.
3. Проверка при активном прожиге: снижение ATST не должно запускаться; при критической ошибке ED03/TCM — немедленный откат.
4. Проверка multi-PID on/off и fallback: `MultiPidState` не должен получать экспериментальные ошибки ATST.
5. Проверка обрыва связи/переподключения: сброс ступени и повторный baseline.
6. Проверка ручного терминала: команда `ATST ...` сбрасывает оптимизатор.

## Дополнение 0.9.3.2 — лог

- Исправлен автоскролл списка журнала: прокрутка к последней записи выполняется по `LogEntry.id` при каждом обновлении, включая случай заполненного буфера 2000 записей.
- При старте процесса автоматически включается запись лога на первые 5 минут (`ObdController.startAutoRecording()` из `KiaMonitorApplication.onCreate()`). После 5 минут автозапись выключается; ручное включение/выключение пользователем отменяет таймер и сохраняет пользовательский выбор.

## Следующие этапы

Не начаты. Ожидают подтверждения владельца после этапа 1.

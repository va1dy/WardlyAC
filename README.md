<div align="center">

# WardlyAC

**Облачный ML-античит для PvP · Minecraft 1.17 - 1.21.11 (Java 17 - 25)**

Ловит Smooth KillAura, AimAssist и SnapAura в облаке с нагрузкой **0.00 мс на TPS**.
Доступен как **чистый ML-плагин без Grim** (`wardlyac-ml.jar`) или **ML + GrimAC** (`wardlyac-full.jar`).

[![Website](https://img.shields.io/badge/Website-wardly.ryzn.pro-5ea2ff?style=flat-square)](https://www.wardly.ryzn.pro)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.17--1.21.11-4ade80?style=flat-square)](https://www.wardly.ryzn.pro/wiki)
[![Java](https://img.shields.io/badge/Java-17--25-f59e0b?style=flat-square)](https://www.wardly.ryzn.pro/wiki)
[![License: GPLv3](https://img.shields.io/badge/License-GPLv3-blue?style=flat-square)](./LICENSE)

[Сайт](https://www.wardly.ryzn.pro) · [Панель и бесплатный ключ](https://www.wardly.ryzn.pro/register) · [Вики](https://www.wardly.ryzn.pro/wiki)

**Русский** · [English](README.en.md)

</div>

---

## Две версии плагина

| Версия | JAR | Размер | Состав | Для чего подходит |
|---|---|---:|---|---|
| **Чистый ML** | `wardlyac-ml.jar` | ~5.2 MB | Только облачный ML-детект боя (**0 классов `ac.grim.*`**, 2 daemon-потока) | Второй слой поверх Grim, Vulcan, Matrix, Polar и др. |
| **ML + GrimAC** | `wardlyac-full.jar` | ~12.9 MB | Облачный ML + полные проверки GrimAC + `/ac tags`, `/ac fakeplayer` | Всё в одном JAR |

Обе версии собраны под **байт-код Java 17** (`major 61`) и нативно работают на **Java 17 - 25** (Paper, Purpur и Leaf **1.17 - 1.21.11**).

---

## Реальный замер TPS / MSPT (Spark)

Проверено через [Spark](https://spark.lucko.me/) на **GraalVM Java 25**:

- **Тестовый сервер с 55+ плагинами** ([Spark отчёт](https://spark.lucko.me/1KwBq6usWj)):
  - TPS: **`20.0`** (5s - 15m), медиана MSPT **`0.9 ms`**
  - WardlyAC на главном `Server thread`: **`0.00 ms` (`0.000%`)**
  - Все потоки ([Spark отчёт](https://spark.lucko.me/yP23FEMkLy)): фоновые потоки WardlyAC **`0.00 ms`**, PacketEvents Netty **`0.010%`** (`~0.010 ms/tick`)
- **Минимальный сервер (только WardlyAC + Spark):**
  - TPS: **`20.0`**, MSPT **`0.1 / 0.1 / 0.1 ms`**, CPU **`0%`**

Вся обработка ML выполняется в облаке WardlyAC - плагин остаётся лёгким тонким клиентом и отправляет компактный бинарный поток боя по WSS (`49 Б/тик`, ~8.5 Кбит/с на активного игрока в PvP).

---

## Быстрый старт

1. Зарегистрируйся на **[www.wardly.ryzn.pro](https://www.wardly.ryzn.pro/register)** (бесплатный тариф FREE защищает до 2 серверов).
2. Скачай `wardlyac-ml.jar` (Чистый ML) или `wardlyac-full.jar` (ML + Grim) в личном кабинете.
3. Положи JAR в папку `/plugins` и перезапусти сервер.
4. Привяжи ключ в игре или из консоли:
   ```text
   /ac key <ТВОЙ_КЛЮЧ>
   ```
5. Переключай модели в любой момент без смены ключа:
   ```text
   /ac model pro
   /ac model flash
   ```

### Команды

- `/ac status` - статус подключения, активная модель и лимиты
- `/ac key <key>` - привязать ключ и подключиться к облаку
- `/ac model [id|auto]` - список моделей или переключение (`flash`, `pro`, `test`, legacy-чекпоинты)
- `/ac alerts` - включить/выключить ML-алерты
- `/ac inspect <player>` - GUI проверки вероятностей по игроку
- `/ac telemetry <on|off>` - включить телеметрию (`-25%` к расходу квоты)
- `/ac reload` - перезагрузить `wardly.yml`

---

## Сборка из исходников

Для компиляции нужен toolchain **Java 21+** (на выходе байт-код Java 17 для **Java 17 - 25**):

```bash
./gradlew :ml-only:shadowJar :bukkit:shadowJar --console=plain
```

Результаты сборки:
- `ml-only/build/libs/wardlyac-ml.jar` (чистый ML, 0 классов Grim)
- `bukkit/build/libs/wardlyac-full.jar` (ML + GrimAC)

---

## Лицензия и благодарности

Этот репозиторий содержит **открытую клиентскую часть** плагина WardlyAC под лицензией **[GNU General Public License v3.0](./LICENSE)** в полном соответствии с лицензией **[GrimAC](https://github.com/GrimAnticheat/Grim)**.

- Работает на **[PacketEvents](https://github.com/retrooper/packetevents)**
- `wardlyac-full.jar` основан на **[GrimAC](https://github.com/GrimAnticheat/Grim)** (GPLv3)
- `wardlyac-ml.jar` (`ml-only/`) - отдельный модуль **без кода GrimAC**
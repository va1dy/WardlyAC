# WardlyAC

<p>
  <img src="assets/logo.webp" width="160" alt="WardlyAC"><br><br>
  <a href="https://www.wardly.ryzn.pro"><img src="https://img.shields.io/badge/сайт-wardly.ryzn.pro-5ea2ff.svg" alt="Website"></a>
  <a href="https://www.wardly.ryzn.pro/register"><img src="https://img.shields.io/badge/ключ-FREE-22c55e.svg" alt="Free Key"></a>
  <a href="https://www.wardly.ryzn.pro/wiki"><img src="https://img.shields.io/badge/доки-wiki-8b5cf6.svg" alt="Wiki"></a>
  <a href="https://spark.lucko.me/1KwBq6usWj"><img src="https://img.shields.io/badge/TPS-0.00ms-22c55e.svg" alt="Spark TPS"></a>
  <a href="./LICENSE"><img src="https://img.shields.io/github/license/va1dy/WardlyAC.svg" alt="License"></a>
</p>

Облачный ML-античит для Minecraft **1.17 – 1.21.11** (Java **17 – 25**). Ловит
Smooth KillAura, AimAssist и SnapAura в облаке с нагрузкой **0.00 мс на TPS**.

**Русский** · [English](README.en.md)

```text
/ac key <ТВОЙ_КЛЮЧ>
/ac model pro
```

Чтобы начать, зарегистрируйся на [wardly.ryzn.pro](https://www.wardly.ryzn.pro/register)
(тариф FREE защищает до 2 серверов), скачай нужный JAR и закинь в `/plugins`.
Подробности — в [вики](https://www.wardly.ryzn.pro/wiki).

> [!TIP]
> Уже стоит Grim, Vulcan, Matrix или Polar? Бери **`wardlyac-ml.jar`** — внутри
> **0 классов GrimAC**, он работает тихо вторым слоем только на PvP-бой.

## Версии

- **`wardlyac-ml.jar`** (`~5.2 MB`) — чистый облачный ML, без Grim и конфликтов.
- **`wardlyac-full.jar`** (`~12.9 MB`) — ML + полные проверки GrimAC, `/ac tags`, `/ac fakeplayer`.

## Производительность

Замеры [Spark](https://spark.lucko.me/1KwBq6usWj) на GraalVM Java 25:

- Тестовый сервер (55+ плагинов): **20.0 TPS**, MSPT **0.9 ms**, WardlyAC на `Server thread` — **0.00 ms** ([все потоки](https://spark.lucko.me/yP23FEMkLy)).
- Чистый сервер (WardlyAC + Spark): **20.0 TPS**, MSPT **0.1 ms**, CPU **0%**.

## Сборка

```bash
./gradlew :ml-only:shadowJar :bukkit:shadowJar --console=plain
```

Нужен toolchain Java 21+; на выходе байт-код Java 17 (`major 61`) для Java 17 – 25.

## Команды

```text
/ac status             статус облака и активная модель
/ac key <key>          привязать лицензионный ключ
/ac model [id|auto]    выбрать модель (flash, pro, test, legacy)
/ac alerts             вкл/выкл ML-алерты
/ac inspect <player>   GUI с вероятностями по игроку
/ac telemetry on|off   -25% к расходу квоты при включении
```

## Лицензия

[GNU General Public License v3.0](./LICENSE) — основано на [GrimAC](https://github.com/GrimAnticheat/Grim) и [PacketEvents](https://github.com/retrooper/packetevents).
Модуль `ml-only/` (`wardlyac-ml.jar`) не содержит кода GrimAC.
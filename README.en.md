# WardlyAC

<p>
  <img src="assets/logo.webp" width="160" alt="WardlyAC"><br><br>
  <a href="https://www.wardly.ryzn.pro"><img src="https://img.shields.io/badge/web-wardly.ryzn.pro-5ea2ff.svg" alt="Website"></a>
  <a href="https://www.wardly.ryzn.pro/register"><img src="https://img.shields.io/badge/key-FREE-22c55e.svg" alt="Free Key"></a>
  <a href="https://www.wardly.ryzn.pro/wiki"><img src="https://img.shields.io/badge/docs-wiki-8b5cf6.svg" alt="Wiki"></a>
  <a href="https://spark.lucko.me/1KwBq6usWj"><img src="https://img.shields.io/badge/TPS-0.00ms-22c55e.svg" alt="Spark TPS"></a>
  <a href="./LICENSE"><img src="https://img.shields.io/github/license/va1dy/WardlyAC.svg" alt="License"></a>
</p>

Cloud ML PvP anti-cheat for Minecraft **1.17 – 1.21.11** (Java **17 – 25**).
Detects Smooth KillAura, AimAssist, and SnapAura in the cloud with **0.00 ms TPS impact**.

[Русский](README.md) · **English**

```text
/ac key <YOUR_LICENSE_KEY>
/ac model pro
```

To get started, sign up at [wardly.ryzn.pro](https://www.wardly.ryzn.pro/register)
(FREE covers up to 2 servers), drop the JAR into `/plugins`, and link your key.
See the [wiki](https://www.wardly.ryzn.pro/wiki) for full documentation.

> [!TIP]
> Already running Grim, Vulcan, Matrix, or Polar? Pick **`wardlyac-ml.jar`** —
> it ships with **0 GrimAC classes** and runs cleanly as a second PvP layer.

## Editions

- **`wardlyac-ml.jar`** (`~5.2 MB`) — standalone Pure ML, zero Grim code or conflicts.
- **`wardlyac-full.jar`** (`~12.9 MB`) — ML + full GrimAC checks, `/ac tags`, `/ac fakeplayer`.

## Performance

Measured with [Spark](https://spark.lucko.me/1KwBq6usWj) on GraalVM Java 25:

- Test server (55+ plugins): **20.0 TPS**, MSPT **0.9 ms**, WardlyAC on `Server thread` — **0.00 ms** ([all threads](https://spark.lucko.me/yP23FEMkLy)).
- Minimal server (WardlyAC + Spark): **20.0 TPS**, MSPT **0.1 ms**, CPU **0%**.

## Build

```bash
./gradlew :ml-only:shadowJar :bukkit:shadowJar --console=plain
```

Requires Java 21+ toolchain to build; emits Java 17 bytecode (`major 61`) for Java 17 – 25.

## Commands

```text
/ac status             cloud status and active model
/ac key <key>          bind license key
/ac model [id|auto]    switch model (flash, pro, test, legacy)
/ac alerts             toggle ML alerts
/ac inspect <player>   combat probability GUI
/ac telemetry on|off   -25% quota consumption when enabled
```

## License

[GNU General Public License v3.0](./LICENSE) — built on [GrimAC](https://github.com/GrimAnticheat/Grim) and [PacketEvents](https://github.com/retrooper/packetevents).
The `ml-only/` module (`wardlyac-ml.jar`) contains zero GrimAC code.
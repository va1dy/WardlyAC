<div align="center">

# WardlyAC

**Cloud ML PvP Anti-Cheat for Minecraft 1.17 - 1.21.11 (Java 17 - 25)**

Detects Smooth KillAura, AimAssist, and SnapAura in the cloud with **0.00 ms TPS impact**.
Available as a **standalone Grim-free Pure ML plugin** (`wardlyac-ml.jar`) or **ML + GrimAC** (`wardlyac-full.jar`).

[![Website](https://img.shields.io/badge/Website-wardly.ryzn.pro-5ea2ff?style=flat-square)](https://www.wardly.ryzn.pro)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.17--1.21.11-4ade80?style=flat-square)](https://www.wardly.ryzn.pro/wiki)
[![Java](https://img.shields.io/badge/Java-17--25-f59e0b?style=flat-square)](https://www.wardly.ryzn.pro/wiki)
[![License: GPLv3](https://img.shields.io/badge/License-GPLv3-blue?style=flat-square)](./LICENSE)

[Website](https://www.wardly.ryzn.pro) · [Dashboard & Free Key](https://www.wardly.ryzn.pro/register) · [Wiki](https://www.wardly.ryzn.pro/wiki)

</div>

---

## Demo

> _Demo GIF coming soon — KillAura / Smooth AimAssist detection + `/ac inspect` GUI + live Spark TPS profile._

<!-- Replace with your recorded GIF:
<p align="center">
  <img src="docs/demo.gif" alt="WardlyAC Detection Demo" width="760" />
</p>
-->

---

## Two Editions

| Edition | JAR | Size | Contents | Best For |
|---|---|---:|---|---|
| **Pure ML** | `wardlyac-ml.jar` | ~5.2 MB | Cloud ML combat detection only (**0 `ac.grim.*` classes**, 2 daemon threads) | Running as a second layer on top of Grim, Vulcan, Matrix, Polar, etc. |
| **ML + GrimAC** | `wardlyac-full.jar` | ~12.9 MB | Cloud ML + full GrimAC movement & world checks + `/ac tags`, `/ac fakeplayer` | All-in-one anti-cheat solution |

Both editions emit **Java 17 bytecode** (`major 61`) and run natively on **Java 17 through Java 25** across Paper, Purpur, and Leaf **1.17 - 1.21.11**.

---

## Real TPS / MSPT Impact (Spark)

Measured with [Spark](https://spark.lucko.me/) on **GraalVM Java 25**:

- **Test server with 55+ plugins** ([Spark report](https://spark.lucko.me/1KwBq6usWj)):
  - TPS: **`20.0`** (5s - 15m), MSPT median **`0.9 ms`**
  - WardlyAC on Main `Server thread`: **`0.00 ms` (`0.000%`)**
  - All threads profile ([Spark report](https://spark.lucko.me/yP23FEMkLy)): WardlyAC async threads **`0.00 ms`**, PacketEvents Netty **`0.010%`** (`~0.010 ms/tick`)
- **Minimal server (WardlyAC + Spark only):**
  - TPS: **`20.0`**, MSPT **`0.1 / 0.1 / 0.1 ms`**, Process CPU **`0%`**

All heavy ML inference runs off-server in the WardlyAC Cloud — the plugin is a lightweight thin client streaming compact binary combat frames over WSS (`49 B/tick`, ~8.5 Kbit/s per active fighter).

---

## Quick Start

1. Register at **[www.wardly.ryzn.pro](https://www.wardly.ryzn.pro/register)** (FREE plan protects up to 2 servers).
2. Download `wardlyac-ml.jar` (Pure ML) or `wardlyac-full.jar` (ML + Grim) from your profile.
3. Put the JAR into `/plugins` and restart your server.
4. Connect your license key in-game or from console:
   ```text
   /ac key <YOUR_LICENSE_KEY>
   ```
5. Switch models anytime without changing your key:
   ```text
   /ac model pro
   /ac model flash
   ```

### Commands

- `/ac status` — connection state, active model, quota info
- `/ac key <key>` — bind license key and connect to cloud
- `/ac model [id|auto]` — list or switch active ML model (`flash`, `pro`, `test`, legacy checkpoints)
- `/ac alerts` — toggle ML alerts for yourself
- `/ac inspect <player>` — open combat probability inspection GUI
- `/ac telemetry <on|off>` — enable telemetry for `-25%` quota consumption
- `/ac reload` — reload `wardly.yml`

---

## Build from Source

Requires **Java 21+** toolchain to compile (outputs Java 17 bytecode compatible with Java 17 - 25):

```bash
./gradlew :ml-only:shadowJar :bukkit:shadowJar --console=plain
```

Outputs:
- `ml-only/build/libs/wardlyac-ml.jar` (standalone Pure ML, zero Grim classes)
- `bukkit/build/libs/wardlyac-full.jar` (ML + GrimAC)

---

## License & Credits

This repository contains the **open-source client plugin layer** of WardlyAC, released under the **[GNU General Public License v3.0](./LICENSE)** in full compliance with **[GrimAC](https://github.com/GrimAnticheat/Grim)** (on which `wardlyac-full.jar` is based).

- Powered by **[PacketEvents](https://github.com/retrooper/packetevents)**
- `wardlyac-full.jar` built on **[GrimAC](https://github.com/GrimAnticheat/Grim)** (GPLv3)
- `wardlyac-ml.jar` (`ml-only/`) is a standalone module with **zero GrimAC code**

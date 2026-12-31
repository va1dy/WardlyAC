<div align="center">

# WardlyAC

**Cloud ML PvP Anti-Cheat · Minecraft 1.17 – 1.21.11 · Java 17 – 25**

Detects **Smooth KillAura**, **AimAssist**, and **SnapAura** in the cloud with **0.00 ms TPS impact**.
Available as a **standalone Grim-free Pure ML plugin** (`wardlyac-ml.jar`) or **ML + GrimAC** (`wardlyac-full.jar`).

<br/>

[![Website](https://img.shields.io/badge/Website-wardly.ryzn.pro-5ea2ff?style=for-the-badge&logo=googlechrome&logoColor=white)](https://www.wardly.ryzn.pro)
[![Free Key](https://img.shields.io/badge/Get_Key-FREE-22c55e?style=for-the-badge&logo=keycdn&logoColor=white)](https://www.wardly.ryzn.pro/register)
[![Wiki](https://img.shields.io/badge/Docs-Wiki-8b5cf6?style=for-the-badge&logo=readthedocs&logoColor=white)](https://www.wardly.ryzn.pro/wiki)
[![Spark TPS](https://img.shields.io/badge/Spark_Profile-0.00ms_TPS-f59e0b?style=for-the-badge&logo=zapier&logoColor=white)](https://spark.lucko.me/1KwBq6usWj)

![Minecraft](https://img.shields.io/badge/Minecraft-1.17--1.21.11-4ade80?style=flat-square)
![Java](https://img.shields.io/badge/Java-17--25-f59e0b?style=flat-square)
![TPS](https://img.shields.io/badge/Main_Thread-0.00ms-22c55e?style=flat-square)
![License](https://img.shields.io/github/license/va1dy/WardlyAC?style=flat-square&color=5ea2ff)
![Stars](https://img.shields.io/github/stars/va1dy/WardlyAC?style=flat-square&color=eab308)
![Last Commit](https://img.shields.io/github/last-commit/va1dy/WardlyAC?style=flat-square&color=94a3b8)

[Русский](README.md) · **English**

</div>

---

## Why WardlyAC

<table>
  <tr>
    <td width="33%" valign="top">
      <b>0.00 ms TPS Impact</b><br/>
      <sub>All ML inference runs in the cloud. The plugin only streams compact binary combat frames over WSS (<code>49 B/tick</code> ≈ 8.5 Kbit/s per active fighter).</sub>
    </td>
    <td width="33%" valign="top">
      <b>Catches What Rules Miss</b><br/>
      <sub>Trained models analyze head-aim kinematics to catch subtle Smooth AimAssist and KillAura with <code>0.00 FP/h</code> on strict OOF benchmarks.</sub>
    </td>
    <td width="33%" valign="top">
      <b>Open-Source Thin Client</b><br/>
      <sub>The entire plugin layer is open source under GPLv3 - zero hidden backdoors, zero obfuscation.</sub>
    </td>
  </tr>
</table>

---

## Two Editions

| Edition | File | Size | Contents | Best For |
| :--- | :--- | :---: | :--- | :--- |
| **Pure ML** | `wardlyac-ml.jar` | `~5.2 MB` | Cloud ML combat detection only (**0 `ac.grim.*` classes**, 2 daemon threads) | Running as a second layer on top of **Grim, Vulcan, Matrix, Polar** |
| **ML + GrimAC** | `wardlyac-full.jar` | `~12.9 MB` | Cloud ML + full GrimAC movement & world checks + `/ac tags`, `/ac fakeplayer` | All-in-one anti-cheat solution |

> Both editions compile to **Java 17 bytecode** (`major 61`) and run natively on **Java 17 – 25** across Paper, Purpur, and Leaf **1.17 – 1.21.11**.

---

## Real Benchmarks

### Server Performance (Spark · GraalVM Java 25)

| Server | TPS (5s – 15m) | MSPT (med.) | WardlyAC (Main thread) | Async Threads | CPU |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **Test server (55+ plugins)** ([report](https://spark.lucko.me/1KwBq6usWj)) | **`20.0`** | `0.9 ms` | **`0.00 ms` (`0.000%`)** | **`0.00 ms`** ([report](https://spark.lucko.me/yP23FEMkLy)) | `1–2%` |
| **Minimal (WardlyAC + Spark)** | **`20.0`** | **`0.1 ms`** | **`0.00 ms` (`0.000%`)** | **`0.00 ms`** | **`0%`** |

### Model Accuracy (WardlyBench · 4-fold Player-OOF)

| Model | Window | Quota (w/ telemetry) | Wardly Score | FP/h | Stress Traps |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **FLASH** | `20t` | `1x` (`0.75x`) | **`681.3 / 1000`** | **`0.00`** | `0 / 0 / 0` |
| **PRO** | `40t` + `16t` | `2x` (`1.5x`) | **`660.2 / 1000`** | **`0.00`** | `0 / 0 / 0` |

---

## Quick Start

1. Register at **[www.wardly.ryzn.pro](https://www.wardly.ryzn.pro/register)** - the **FREE** plan protects up to **2 servers**.
2. Download **`wardlyac-ml.jar`** (Pure ML) or **`wardlyac-full.jar`** (ML + Grim) from your profile.
3. Drop the JAR into `/plugins` and restart your server.
4. Bind your key in-game or from console:
   ```text
   /ac key <YOUR_LICENSE_KEY>
   ```
5. Switch models anytime without changing your key:
   ```text
   /ac model pro
   /ac model flash
   ```

### Commands

| Command | Description |
| :--- | :--- |
| `/ac status` | Connection status, active model, and quota usage |
| `/ac key <key>` | Bind license key and connect to the cloud |
| `/ac model [id\|auto]` | List available models or switch (`flash`, `pro`, `test`, `legacy`) |
| `/ac alerts` | Toggle ML alerts for yourself |
| `/ac inspect <player>` | Open combat probability inspection GUI |
| `/ac telemetry <on\|off>` | Toggle telemetry (`-25%` quota consumption) |
| `/ac reload` | Reload `wardly.yml` |

---

<details>
<summary><b>Build from Source</b></summary>

<br/>

Requires a **Java 21+** toolchain to compile (outputs Java 17 bytecode compatible with **Java 17 – 25**):

```bash
./gradlew :ml-only:shadowJar :bukkit:shadowJar --console=plain
```

Outputs:
- `ml-only/build/libs/wardlyac-ml.jar` - standalone Pure ML (**0** Grim classes)
- `bukkit/build/libs/wardlyac-full.jar` - ML + GrimAC

</details>

<details>
<summary><b>FAQ</b></summary>

<br/>

**Does `wardlyac-ml.jar` conflict with Grim / Vulcan / Matrix / Polar?**
No. The `ml-only` module is completely decoupled from GrimAC (`0` `ac.grim.*` classes) and runs solely as a cloud PvP combat analysis layer.

**Why enable telemetry?**
Telemetry only records nearby chunks, nearby players, and combat rotations for moderator review and training newer models. Enabling it reduces quota consumption by **-25%**.

**Do I need to update the JAR when new ML models release?**
No. All models, thresholds, and calibrations hot-reload in the cloud - zero plugin reinstalls needed.

</details>

---

<div align="center">

Licensed under **[GNU General Public License v3.0](./LICENSE)** · Powered by **[GrimAC](https://github.com/GrimAnticheat/Grim)** & **[PacketEvents](https://github.com/retrooper/packetevents)**

<sub><code>wardlyac-ml.jar</code> (<code>ml-only/</code> module) is a standalone build containing zero GrimAC code.</sub>

<br/>

[![Open Dashboard](https://img.shields.io/badge/Open_WardlyAC_Dashboard-5ea2ff?style=for-the-badge)](https://www.wardly.ryzn.pro/profile)

</div>
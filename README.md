<div align="center">

# WardlyAC

**Облачный ML-античит для PvP · Minecraft 1.17 – 1.21.11 · Java 17 – 25**

Ловит **Smooth KillAura**, **AimAssist** и **SnapAura** в облаке с нагрузкой **0.00 мс на TPS**.
Работает как **чистый ML-плагин без Grim** (`wardlyac-ml.jar`) или как **ML + GrimAC** (`wardlyac-full.jar`).

<br/>

[![Сайт](https://img.shields.io/badge/Открыть_сайт-wardly.ryzn.pro-5ea2ff?style=for-the-badge&logo=googlechrome&logoColor=white)](https://www.wardly.ryzn.pro)
[![Бесплатный ключ](https://img.shields.io/badge/Получить_ключ-FREE-22c55e?style=for-the-badge&logo=keycdn&logoColor=white)](https://www.wardly.ryzn.pro/register)
[![Вики](https://img.shields.io/badge/Документация-Wiki-8b5cf6?style=for-the-badge&logo=readthedocs&logoColor=white)](https://www.wardly.ryzn.pro/wiki)
[![Spark TPS](https://img.shields.io/badge/Spark_профиль-0.00ms_TPS-f59e0b?style=for-the-badge&logo=zapier&logoColor=white)](https://spark.lucko.me/1KwBq6usWj)

![Minecraft](https://img.shields.io/badge/Minecraft-1.17--1.21.11-4ade80?style=flat-square)
![Java](https://img.shields.io/badge/Java-17--25-f59e0b?style=flat-square)
![TPS](https://img.shields.io/badge/Main_Thread-0.00ms-22c55e?style=flat-square)
![License](https://img.shields.io/github/license/va1dy/WardlyAC?style=flat-square&color=5ea2ff)
![Stars](https://img.shields.io/github/stars/va1dy/WardlyAC?style=flat-square&color=eab308)
![Last Commit](https://img.shields.io/github/last-commit/va1dy/WardlyAC?style=flat-square&color=94a3b8)

**Русский** · [English](README.en.md)

</div>

---

## Почему WardlyAC

<table>
  <tr>
    <td width="33%" valign="top">
      <b>0.00 мс на TPS</b><br/>
      <sub>Весь ML-инференс работает в облаке. Плагин только отправляет компактные кадры боя по WSS (<code>49 Б/тик</code> ≈ 8.5 Кбит/с на бойца).</sub>
    </td>
    <td width="33%" valign="top">
      <b>Ловит то, что пропускают обычные чеки</b><br/>
      <sub>Обученные модели анализируют кинематику наведения и находят плавный Smooth AimAssist и KillAura с <code>0.00 FP/h</code> на тестах.</sub>
    </td>
    <td width="33%" valign="top">
      <b>Открытый тонкий клиент</b><br/>
      <sub>Исходный код плагина полностью открыт под GPLv3 - никаких скрытых бэкдоров и обфускации.</sub>
    </td>
  </tr>
</table>

---

## Две версии плагина

| Версия | Файл | Размер | Что внутри | Когда ставить |
| :--- | :--- | :---: | :--- | :--- |
| **Чистый ML** | `wardlyac-ml.jar` | `~5.2 MB` | Только облачный ML-детект боя (**0 классов `ac.grim.*`**, 2 daemon-потока) | Второй слой поверх **Grim, Vulcan, Matrix, Polar** без конфликтов |
| **ML + GrimAC** | `wardlyac-full.jar` | `~12.9 MB` | Облачный ML + полные проверки GrimAC + `/ac tags`, `/ac fakeplayer` | Один античит «всё в одном» |

> Обе версии собираются в байт-код **Java 17** (`major 61`) и нативно работают на **Java 17 – 25** (Paper, Purpur, Leaf **1.17 – 1.21.11**).

---

## Реальные замеры и бенчмарки

### Нагрузка на сервер (Spark · GraalVM Java 25)

| Сервер | TPS (5s – 15m) | MSPT (мед.) | WardlyAC (Main thread) | Фоновые потоки | CPU |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **Тест с 55+ плагинами** ([отчёт](https://spark.lucko.me/1KwBq6usWj)) | **`20.0`** | `0.9 ms` | **`0.00 ms` (`0.000%`)** | **`0.00 ms`** ([отчёт](https://spark.lucko.me/yP23FEMkLy)) | `1–2%` |
| **Чистый сервер (WardlyAC + Spark)** | **`20.0`** | **`0.1 ms`** | **`0.00 ms` (`0.000%`)** | **`0.00 ms`** | **`0%`** |

### Точность моделей (WardlyBench · 4-fold Player-OOF)

| Модель | Окно | Квота (с телеметрией) | Wardly Score | FP/h | Стресс-ловушки |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **FLASH** | `20t` | `1x` (`0.75x`) | **`681.3 / 1000`** | **`0.00`** | `0 / 0 / 0` |
| **PRO** | `40t` + `16t` | `2x` (`1.5x`) | **`660.2 / 1000`** | **`0.00`** | `0 / 0 / 0` |

---

## Быстрый старт

1. Зарегистрируйся на **[www.wardly.ryzn.pro](https://www.wardly.ryzn.pro/register)** - тариф **FREE** бесплатный и защищает до **2 серверов**.
2. Скачай **`wardlyac-ml.jar`** (Чистый ML) или **`wardlyac-full.jar`** (ML + Grim) в личном кабинете.
3. Положи JAR в `/plugins` и перезапусти сервер.
4. Привяжи ключ в игре или в консоли:
   ```text
   /ac key <ТВОЙ_КЛЮЧ>
   ```
5. Переключай модели в любой момент без смены ключа:
   ```text
   /ac model pro
   /ac model flash
   ```

### Основные команды

| Команда | Описание |
| :--- | :--- |
| `/ac status` | Статус подключения, активная модель и расход квоты |
| `/ac key <key>` | Привязать лицензионный ключ и подключиться к облаку |
| `/ac model [id\|auto]` | Показать доступные модели или переключить (`flash`, `pro`, `test`, `legacy`) |
| `/ac alerts` | Включить или выключить ML-алерты для себя |
| `/ac inspect <player>` | Открыть GUI с историей вероятностей игрока |
| `/ac telemetry <on\|off>` | Включить телеметрию (`-25%` к расходу квоты) |
| `/ac reload` | Перезагрузить `wardly.yml` |

---

<details>
<summary><b>Сборка из исходников</b></summary>

<br/>

Требуется toolchain **Java 21+** для компиляции (на выходе байт-код Java 17 для **Java 17 – 25**):

```bash
./gradlew :ml-only:shadowJar :bukkit:shadowJar --console=plain
```

Готовые файлы:
- `ml-only/build/libs/wardlyac-ml.jar` - чистый ML (**0** классов Grim)
- `bukkit/build/libs/wardlyac-full.jar` - ML + GrimAC

</details>

<details>
<summary><b>Частые вопросы (FAQ)</b></summary>

<br/>

**Конфликтует ли `wardlyac-ml.jar` с Grim / Vulcan / Matrix / Polar?**
Нет. Модуль `ml-only` полностью отделён от GrimAC (внутри `0` классов `ac.grim.*`) и работает только как облачный слой анализа PvP-боя.

**Зачем включать телеметрию?**
Телеметрия собирает только чанки вокруг боя, ближайших игроков и ротации для ручной разметки и обучения новых моделей. При включении расход квоты снижается на **-25%**.

**Нужно ли обновлять JAR при выходе новых ML-моделей?**
Нет. Все модели, пороги и калибровки обновляются в облаке мгновенно - переустанавливать плагин не нужно.

</details>

---

<div align="center">

Лицензия **[GNU General Public License v3.0](./LICENSE)** · Основано на **[GrimAC](https://github.com/GrimAnticheat/Grim)** и **[PacketEvents](https://github.com/retrooper/packetevents)**

<sub><code>wardlyac-ml.jar</code> (модуль <code>ml-only/</code>) является независимой сборкой и не содержит кода GrimAC.</sub>

<br/>

[![Открыть панель](https://img.shields.io/badge/Открыть_панель_WardlyAC-5ea2ff?style=for-the-badge)](https://www.wardly.ryzn.pro/profile)

</div>
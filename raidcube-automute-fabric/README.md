# RaidCube AutoMute (Fabric 1.21.11)

Client-side Fabric mod starter project. It watches visible player chat, matches configured phrases, and submits the configured mute command automatically.

## Important
- This is a starter implementation and has **not been tested against RaidCube's actual chat format or command syntax**.
- Automatic punishment can catch context/quotes or misread a rank-prefixed username. Get server staff permission before using it.
- Default enabled mode is `true` because automatic mode was requested. To stop it in-game, run `/amute off`; to resume, `/amute on`.
- Test locally with `/amute test сын шлюхи`. This command only checks the detector; it does not issue a mute.
- Check that your server accepts `tempmute <nick> 4h 2.8`. Change `config/raidcube-automute.json` if needed.

## Build
Requires JDK 21 and internet access to download Gradle/Fabric dependencies.
1. Install JDK 21.
2. From this directory run `gradle build` (or open the folder in IntelliJ IDEA and import as a Gradle project).
3. The mod jar should appear under `build/libs/`.
4. Put the jar and Fabric API in the `mods` folder for Fabric 1.21.11.

## Configuration
The file is generated at `.minecraft/config/raidcube-automute.json`.
- `enabled`: automatic mode switch
- `commandTemplate`: placeholders `{player}`, `{duration}`, `{reason}`; omit the leading `/`
- `rules`: phrase, duration, reason and enabled flag
- `ignoredPlayers`: nicknames excluded from detection
- `cooldownSeconds`: per-player/per-rule cooldown

Phrase matching is deliberately simple substring matching after normalization. Add phrases carefully; short or broad phrases can cause false positives. The mod does not attempt to determine sarcasm, quotations, or context.


## Rule coverage and evidence
This version includes starter entries for rules 2.1–2.18, but only some are active by default and the automatic heuristics are intentionally limited. Many rules depend on context and cannot be safely inferred from a single chat line. Do not enable the disabled placeholder entries without replacing their phrases with real patterns. Rules 2.1.1 (private messages), 2.1.3 (organizing flood), 2.5, 2.6, 2.7, 2.9, 2.15 and 2.18 need reliable context or explicit patterns and are not fully automated by this starter code.

When a rule matches and a command is sent, the mod writes a `.txt` evidence record to `run/raidcube-automute-evidence/` (the Minecraft game directory), containing time, nickname, rule, chat line and command. It also attempts to save a PNG screenshot of the current game screen. Screenshot API signatures can differ across Minecraft/Fabric mappings, so verify compilation and test screenshots locally; the text record is the fallback. A screenshot of the whole screen may not capture a scrolled-away message. For reliable moderation evidence, confirm the actual chat line remains visible before enabling automatic punishments.

For safety, automatic mode starts OFF. Use `/amute test <text>` to test phrase matching, then `/amute on` only after validating command syntax, chat parsing, and server permission. Use `/amute off` to stop.

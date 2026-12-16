# Bounty HUD (Fabric, Minecraft Java 26.3)

Client-side mod. Needs Fabric Loader 0.19.5+ and Fabric API 0.161.0+26.3. Runs on Java 25 (the launcher bundles it).

## Build the .jar

**Option A - GitHub (no setup):** push this folder to a new GitHub repo.
Actions tab -> "build" -> download the `bountyhud-jar` artifact.

**Option B - locally** (needs JDK 25 and Gradle 9.6.0+):
    gradle build
The jar is `build/libs/bountyhud-1.0.0.jar` (ignore the `-sources` jar).

## Use
- `\` opens settings: scale, placement, offsets, palette (Christmas etc.), sounds. Rebindable in Controls.
- `/bountyhud add <player> <amount>` (500k, 5m, 1.5b), `remove`, `clear`, `settings`
- `/bountyhud preview <fireworks|lightning|nuke|galaxy|disco|insane>`

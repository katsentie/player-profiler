# Player Profiler

A client-side Fabric mod for Minecraft 26.1.x. It keeps a profile of the players you meet, tracks each one by UUID so name changes don't matter, and points out accounts that may belong to the same person, with the reasons.

## Privacy

- Everything it records stays on your computer, in `config/player-profiler/`. That includes chat messages you saw.
- The only network traffic is name lookups (Mojang, then playerdb.co), and those are rate limited.
- It never sends chat or commands to the server.
- An alt link is an estimate and can be wrong. Friends often look alike to it, because they share slang and play at the same times. Don't use it to accuse or harass anyone.
- Check the rules of the server you play on before using it.

## What it shows

- **Player screen**: mouse sensitivity, ping, time seen, chat count, typing speed, active hours, play style and personality traits
- **Alts**: likely matches with a probability and each piece of evidence, plus groups you confirm yourself
- **Messages**: a searchable history of what a player said while you were there
- **Notes**: your own line about a player

## Commands

| Command | What it does |
|---|---|
| `/profiler gui` | Opens the screens |
| `/profiler profile <name>` | Shows a player's profile in chat |
| `/profiler alts <name>` | Likely alts, with reasons |
| `/profiler compare <a> <b>` | All evidence for and against a pair |
| `/profiler same <a> <b>` | Marks two accounts as one person |
| `/profiler different <a> <b>` | Keeps two accounts apart |
| `/profiler names <name>` | Name history |
| `/profiler messages <name>` | Chat history |
| `/profiler note <name> [text]` | Shows or sets your note |
| `/profiler alerts on/off` | Tells you when a likely alt joins |
| `/profiler status` | How much has been recorded |

These run on your client only. The two keys (open the screens, profile the player you look at) are unbound until you set them in Options > Controls.

## Build

Needs JDK 25.

```
./gradlew build
```

Put `build/libs/player-profiler-0.1.0+26.1.jar` in your `mods/` folder with [Fabric API](https://modrinth.com/mod/fabric-api). Mod Menu is optional.

## How alt matching works

Each kind of evidence (sensitivity, ping, online times, movement, key habits, chat style, skins) adds to or subtracts from a score, starting from 1 in 1000 odds. Accounts you have barely seen count for less.

The models in `src/main/resources/assets/player-profiler/models/` were trained on recorded DiamondFire Murder Game rounds, so they fit that game best. They hold totals and common words, not player records. Player names were removed from the word lists.

`src/trainer/` holds the training tools. They read recordings from your own computer, and those recordings aren't included here.

## License

MIT

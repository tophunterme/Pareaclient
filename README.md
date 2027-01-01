PareaClient
Fabric client mod for PareaMind — gives each AI mind a real body in-game.
The mind lives in the server plugin. This mod is the part that actually moves,
mines, eats and fights. Without it, PareaMind can decide but cannot act.
> **Requires [PareaMind](https://github.com/tophunterme/PareaMind)** — the server
> plugin. Install both, or neither works.
What it does
The mind writes a command line in chat (prefix `@`). This mod listens for that
line and hands it to Baritone, which executes it as real player movement and
actions. Observations (position, chat, inventory) are sent back to the plugin to
close the loop.
```
PareaMind (server plugin) ──[chat: @command]──▶ PareaClient (this mod) ──▶ Baritone ──▶ Game
         ▲                                                                                │
         └──────────────────── observation (chat, position, inventory) ───────────────────┘
```
Requirements
	
Server	Purpur 1.21.11 (Paper-compatible) running PareaMind
Client	Minecraft 1.21.11, Fabric, Prism Launcher
Java	21+
Depends on	Baritone (Fabric build for 1.21.11)
Installation
Install Fabric 1.21.11 in Prism Launcher.
Drop the PareaClient JAR into your `mods/` folder.
Add Baritone for the same Minecraft version.
Start the game and join the server under the exact username configured for
that mind in PareaMind's `config.yml`.
Building from source
```
./gradlew build
```
The JAR lands in `build/libs/`. On Windows use `gradlew.bat build`.
Commands it handles
Command	Effect
`@goto <x> <y> <z>`	Walk to a position
`@mine <block>`	Mine a block type nearby
`@follow player <name>`	Follow a player
`@stop`	Stop moving
`@attack`	Attack a hostile mob nearby
`@eat`	Eat food from the inventory
Only these are executed. Anything else is ignored.
Status
Working today: chat with players, autonomous gathering, crafting tools and gear,
tool selection per task, hunting, eating. In development.
License
MIT

# OptiTNT

Setting off large amounts of TNT in vanilla Minecraft quickly stalls server tick times, floods the client with entities and smoke particles, and causes long freezes while chunks rebuild. OptiTNT is a Fabric mod that fixes this bottleneck on both the server and the client without breaking everyday gameplay.

The mod is required on the server (or in single-player) and optional on the client. Vanilla players can still connect to a server running OptiTNT, while installing it on the client adds lightweight rendering for virtual TNTs, automatic particle limiting when FPS drops, and a settings screen in Mod Menu.

Download prebuilt releases on [Modrinth](https://modrinth.com/mod/optitnt).

## Supported Minecraft versions

- `26.4` (Fabric)
- `26.3` (Fabric)
- `26.2` (Fabric)
- `26.1` – `26.1.2` (Fabric)
- `1.21.1` (Fabric, Beta)

Requires **Fabric API**. **Mod Menu** is optional.

## How it works

For small, everyday explosions, OptiTNT caches block lookups during raycasting without changing the blast shape (and if Lithium is installed, OptiTNT steps aside and lets Lithium handle regular explosions). Redstone, dispenser, and water setups such as TNT cannons and player launchers are detected and kept in standard vanilla physics up to a configurable limit.

When a large TNT deposit is lit or too many primed TNTs are active at once, OptiTNT switches to a virtualized simulation instead of spawning thousands of real entities. Block destruction is written directly into chunk sections, chunk updates are paced across ticks so the client does not stutter, lighting is recalculated cleanly, and exposed water or lava is woken up so liquids flow into the crater instead of floating.

During mass detonations, nearby explosions on the same tick are grouped and item drops are capped and merged. Because of that, craters stay close to vanilla in size and look, though they are not block-for-block identical.

## Calculation modes

You can switch between three modes in the config screen or with `/optitnt mode`

| Mode | Behavior |
| :--- | :--- |
| **Accurate Vanilla** *(default)* | Raycast calculation tuned to match vanilla crater volume. |
| **Accurate Advanced** | Wavefront propagation that wraps around corners, walls, and doorways. |
| **Fast** | Simplified crater carving for very large detonations, while still protecting blocks behind obsidian, bedrock, and fluids. |

## Benchmarks

Measured on a dedicated Minecraft 26.3 Fabric server (Intel Core i5-11260H) by detonating solid TNT cubes embedded in solid stone and timing until all explosions finished

| TNT Cube | Engine | Total Time | Effective TPS | Peak Tick | Blocks Destroyed |
| :--- | :--- | :---: | :---: | :---: | :---: |
| **10×10×10** (1,000) | Vanilla | 7.38 s | 16.0 | 444.7 ms | 29,406 |
| **10×10×10** (1,000) | OptiTNT (Accurate Vanilla) | 5.90 s | 20.0 | 81.8 ms | 37,412 |
| **10×10×10** (1,000) | OptiTNT (Accurate Advanced) | 5.27 s | 20.0 | 64.4 ms | 25,451 |
| **15×15×15** (3,375) | Vanilla | 15.55 s | 7.7 | 851.8 ms | 78,679 |
| **15×15×15** (3,375) | OptiTNT (Accurate Vanilla) | 6.88 s | 20.0 | 65.0 ms | 67,720 |
| **15×15×15** (3,375) | OptiTNT (Accurate Advanced) | 5.95 s | 20.0 | 72.1 ms | 64,910 |
| **25×25×25** (15,625) | Vanilla | 75.77 s | 1.7 | 6,464.7 ms | 262,836 |
| **25×25×25** (15,625) | OptiTNT (Accurate Vanilla) | 7.07 s | 20.0 | 63.0 ms | 173,088 |
| **25×25×25** (15,625) | OptiTNT (Accurate Advanced) | 6.42 s | 20.0 | 59.1 ms | 182,845 |

In **Fast** mode on the same setup, a **100×100×100** cube in solid stone finished in **9.17 s** at **20.0 TPS** (peak tick **93.3 ms**, ~3.95M blocks destroyed). Keep in mind that these are controlled server tests — actual TPS and spikes will vary a lot depending on your CPU, world, and modlist.

## Compatibility

OptiTNT is tested on Minecraft 26.1–26.4 and 1.21.1 alongside Sodium, Iris, Lithium, ScalableLux, FerriteCore, ImmediatelyFast, Entity Culling, MoreCulling, Krypton, BadOptimizations, Spark, and Mod Menu.

When ScalableLux is present, OptiTNT uses its native async chunk relighting. Custom modded TNT blocks and entities, tagged or custom-power TNTs, and unbreakable modded blocks are ignored so other mods keep their own behavior.

## Configuration and commands

Everything can be adjusted in `config/optitnt.json` or through Mod Menu (with Balanced, Performance, Visuals, and Vanilla+ presets plus an advanced menu).

Operators also have a few utility commands:
- `/optitnt mode <accurate|advanced|fast>` — change calculation mode
- `/optitnt status` — view active virtual TNT count and tick timings
- `/optitnt toggle` — turn the mod on or off to compare with vanilla
- `/optitnt relight [radius]` — relight nearby chunks
- `/optitnt clear` — stop active virtual TNTs and clear pending queues

## Building from source

Requires **JDK 25** (the `1.21.1` target automatically cross-compiles to Java 21 bytecode).

```bash
# Build all supported Minecraft versions into build/releases/
./gradlew buildAll

# Or build a single version
./gradlew :versions:26.4:build
./gradlew :versions:1.21.1:build
```

## License

OptiTNT is licensed under the [MIT License](LICENSE).

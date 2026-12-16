# Moai Play (`moai_play`)

Plugin de Moai3 para jugar en el TV los juegos de una PC con Apollo o Sunshine.

**Licencia: GPLv3** (`LICENSE.txt`). El núcleo (`com.limelight`, `native/`) sale de
[Artemis](https://github.com/ClassicOldSong/moonlight-android), commit `c5cf27f`, fork de Moonlight.

Cambios sobre Artemis (2026-12-15): sólo quedan red, emparejado, audio y video; sin recursos de
Android, 3D, JmDNS ni pantallas; `PreferenceConfiguration` reducida a lo que lee el decodificador.

- `contract/` — `IPcPlayPlugin` v1. La misma copia vive en `moai3`.
- `plugin/` — `MoaiPlayPlugin` (fachada), `Gamepads` (mandos) y el núcleo.
- `native/` — `moonlight-core` (NDK 28.2).

Compilar: `./scripts/build_plugin.sh` deja en `dist/` lo que va a un release de GitHub.

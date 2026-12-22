# LuaScript — Game-Agnostic Lua 5.3 Scripting & 65C816 Toolkit

**LuaScript** provides Sozo's reusable Lua 5.3 front-end/back-end infrastructure and standalone 65C816 execution toolkit for SNES reverse-engineering and modding plugins:

- **Lua 5.3 Lexer, Parser & AST (`sozo.luascript.compile`):** Zero-dependency Lua 5.3 parser (`LuaLexer`, `LuaParser`, `LuaSourceAst`) with source positions, block header metadata comments, and macro/preprocessor support (`DslPreprocessor`).
- **Structured CFG Emitter (`sozo.luascript.emit.StructuredLuaEmitter`):** Bridges `sozo-plugin-api`'s `GenericCfg` / `GenericCfgStructurer` (`Seq`, `If`, `While`, `Switch`, `Return`, `Label`, `Goto`) directly into clean, indented Lua 5.3 functions.
- **Standalone 65C816 CPU Interpreter (`sozo.luascript.runtime.MiniCpu65816`):** Complete 256-opcode deterministic 65C816 simulator over pluggable `MemoryBus` + `CopHandler` + `JumpHook` interfaces.
- **SNES Naming & Viewport Models (`sozo.luascript.names`, `sozo.luascript.viewport`):** Standard SNES hardware register tables (`SnesHardwareRegs`), JSON symbol/coordinate maps (`NamesMap`, `MapCoordsIndex`), aspect-ratio-independent `ViewportContext`, and `CollisionBoundsValidator`.

Game-specific script lifters, opcode tables, and compilers live in external `SozoGamePlugin` implementations (`ScriptLiftAdapter`).

## Build & Test
```bash
./gradlew check
```

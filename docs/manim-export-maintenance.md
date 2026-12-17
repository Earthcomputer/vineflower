# Maintaining the manim export downstream

The manim export (see `manim-export.md`) only exists in this fork, so every merge from upstream can break it. These
notes cover where merge conflicts will happen, which upstream changes break the export without a conflict or a compile
error, and what to check after each merge.

The export was written against upstream `1060443b` ("Fix crashes on some non-java jars").

## How the feature is spread out

Most of the code is in files that upstream doesn't have, so it never conflicts:

- `src/org/jetbrains/java/decompiler/util/debug/`: everything except the hooks
- `resources/org/jetbrains/java/decompiler/util/debug/manim_runtime.py`
- `test/org/jetbrains/java/decompiler/debug/`, `plugins/kotlin/src/test/.../KotlinManimExportTest.java`
- `docs/manim-export*.md`

The rest is woven into upstream files. These are the conflict hotspots:

| File | What was changed | Conflict risk |
|---|---|---|
| `main/rels/MethodProcessor.java` | `if (X) rec.add(...)` became `rec.record(..., X)`; 4 `setPhase` calls; the record is created (and its listener attached) before bytecode parsing; `rec.bytecode(...)`/`rec.graph(...)` after each control flow graph pass; a `BuildStatements` stage after `parseGraph`; `proc.setRecordSubsteps(true)` before `processStatement` | **High**: upstream edits this pipeline often |
| `modules/decompiler/decompose/DomHelper.java`, `DomTracer.java` | `tracer.substep(...)` after each statement found and each subgraph step; `tracer.substeps = iteration == 0` | Medium |
| `modules/decompiler/StackVarsProcessor.java` | `DecompileRecord.substep(...)` after each inlining (with `pendingValues(...)`, the values waiting in `mapVarValues` and the queued `stackMaps`, as memory) and each simplification round; `mt` passed to `iterateStatements` | Medium |
| `modules/decompiler/ExprProcessor.java` | `setRecordSubsteps`; in `processStatement` a substep after each block and after successors get a copy of the stack; in `processBlock` a substep after each instruction (`instructionSubsteps`), with `stackItems(...)` as memory | Medium: `processBlock` is a long switch, the substep is after it |
| `modules/decompiler/stats/BasicBlockStatement.java` | `setDebugProgress`: a block half converted to expressions shows its expressions, then the instructions left | Low |
| `struct/.../VarExprent.java` (`toDebugJava`) | LVT name shown as the text | Low |
| every `exps/*Exprent.java` and `stats/*Statement.java` | a `toDebugJava` / `appendDebugBody` method, and `return markCopy(...)` in `copy()` / `getSimpleCopy()` | Medium: usually one-line conflicts in `copy()` |
| `exps/Exprent.java`, `stats/Statement.java` | the `copyLineage` field, `markCopy`, the default debug text | Low |
| `main/rels/DecompileRecord.java` | phase, listener, `record`, `setPhase`, `loopDetail` | Low |
| `main/ClassesProcessor.java` | `beginClass`, `classStage(...)` after each class-level step, `classJava(...)` after `reformat`, `endClass` in the `writeClass` `finally` | Medium |
| `main/ClassWriter.java` | late `DecompileRecord` with phase and listener, `record(...)`, `classStage(...)` calls in `invokeProcessors`; `ManimExporter.methodJava(...)` right after both `root.toJava(...)` calls that write method bodies | Medium |
| `main/extern/IFernflowerPreferences.java` | `MANIM_EXPORT_TARGET`, `MANIM_EXPORT_DIR` and their defaults | Low: trivial conflicts next to new options |
| `plugins/kotlin/.../expr/K*Exprent.java` | `markCopy` in `copy()` only | Low |
| `build.gradle` | `main.resources.srcDirs 'resources'` | Low |

## Resolving conflicts

### `MethodProcessor`

The rewrite is purely mechanical. When upstream changes one of these stages, take upstream's version and re-wrap it:

```java
// upstream
if (Helper.doThing(root)) {
  decompileRecord.add("DoThing", root);
  continue;
}
// fork
if (decompileRecord.record("DoThing", root, Helper.doThing(root))) {
  continue;
}
```

- `record` returns its `changed` argument, so `if (record(...))` behaves exactly like `if (X)`. The condition is still
  evaluated exactly once.
- Keep upstream's short-circuit prefix *outside* the `record` call (`root.hasLoops() && decompileRecord.record(...)`),
  so that a stage whose precondition fails isn't reported as attempted. A few stages, such as `ProcessSwitchPatternMatch`,
  `ProcessSwitchExpr` and `ProcessFinally_Post`, were deliberately left as a guarded `add`: their guard is a cheap
  precondition, not the pass itself.
- **New upstream stages** that use plain `add` still work: `add` notifies the listener. They just aren't shown when
  they ran without changing anything. Convert them to `record` if the "flick by" matters.
- **Phase boundaries.** `setPhase(EXPRESSION_BUILDING)` must stay directly before the expression building (`ExprProcessor`),
  `setPhase(MAIN_LOOP)` before the main loop, and `setPhase(POST_PROCESSING)` after `MainLoopEnd`. If upstream adds or
  moves stages across these points, the phase determines which inlays are shown (see `DecompilePhase` helpers such as
  `hasExprents` and `hasVarVersions`), so put the boundary where the data actually starts or stops existing.
- `decompileRecord.setListener(ManimExporter.methodListener(cl, mt))` must run before the first stage is recorded, and
  `debugCurrentDecompileRecord.set(decompileRecord)` before `parseGraph` and stack variable simplification, as substeps
  find the record through it.
- **Control flow graph passes.** Each pass between `ControlFlowGraph` construction and `parseGraph` is followed by
  `decompileRecord.graph("Name", graph)`. New upstream passes there should get one too, otherwise their effect shows
  up merged into the next one. `setPhase(STRUCTURING, null)` must stay right before `parseGraph` (and before
  `createStatement` on the language spec path).
- **Substeps.** `DecompileRecord.substep(mt, stat, name)` only does something for the method being recorded on the
  current thread. The calls in `DomHelper` and `StackVarsProcessor` go right after a transformation that left the tree
  consistent; if upstream restructures those loops, put them back after each single transformation. Calls in the middle
  of a transformation would record a broken tree (the snapshot catches errors, but the frame would be wrong).

### `ClassesProcessor` / `ClassWriter`

- `ManimExporter.beginClass(root)` must run before any class processing (currently right before the `BEFORE_PROCESSING`
  class passes). `ManimExporter.endClass(root)` must stay in the `finally` of `writeClass`, *before* `destroyWrappers`,
  because the final snapshot reads the method wrappers.
- Each `classStage(node, "Name")` call goes right after the step it names. If upstream adds class-level steps, add a call
  after them, otherwise their effect is shown merged into the next stage.
- In `invokeProcessors` the late record must keep `new DecompileRecord(mt, DecompilePhase.CLASS_PROCESSING)` and
  `setListener(ManimExporter.classListener(node, methodName))`. The class scene relies on `DecompilerContext.resetMethod`
  being called for each method there (node ids continue each method's counter, and keys are prefixed per method).

### `copy()` and `getSimpleCopy()`

Every implementation must end in `return markCopy(new X(...))`. When upstream changes a copy method, keep upstream's
body and wrap the returned value again. When upstream adds a *new* copy method or node type, add `markCopy`. Without
it, nothing breaks, but the copy fades in instead of animating out of its source.

## Breakage without a conflict

These upstream changes merge cleanly (or fail to compile in an obvious way) but quietly degrade the export.

1. **New fields on existing nodes.** Upstream adds a field to, for example, `VarExprent` or `InvocationExprent` that
   affects decompilation. The debug text won't show it until you add it to that node's `toDebugJava`. The rule: show it
   (usually as an inlay) if it can differ between nodes of that type during a phase, and it's read in that phase or
   later, including by `toJava`. Pick the `InlayKind` that fits, and guard it with the phase in which it's relevant.
2. **New node types.** New `Exprent` or `Statement` subclasses fall back to the generic `ClassName(children)` /
   `prettyId { ... }` text. That's safe, but override `toDebugJava` / `appendDebugBody` for something readable.
3. **Renamed fields and methods** used by debug code break the compile. That's the easy case: fix the debug method.
4. **Side effects in helpers.** Debug code must never call `toJava`, `ExprProcessor.getCastTypeName` or anything else
   that registers imports, assigns names or mutates nodes. Snapshots are taken in the middle of decompilation, so a
   side effect would change the decompiled output. If upstream adds side effects to a helper the debug code calls
   (`VarProcessor.getVarName`, `getVarType`, clashing-name lookups, `DebugJava.typeName`'s dependencies), stop calling
   it. `ManimExportTest` catches most of this; see below.
5. **Renamed stages.** `StageAnimator` (and `StageDescriptions`) pick the animation style, group order, pace and description by **regex on the stage name** (e.g.
   `SimplifyStackVars(_PPMM_\d+)?`, `ProcessFinally_\d+`). If upstream renames a stage, the rule silently stops
   matching and the stage falls back to the generic style and the inside-out order. Re-check the rule list against the
   names used in `MethodProcessor` after merges that touch it.
6. **Changed traversal order.** The group order for each stage (`INSIDE_OUT` by default, `OUTSIDE_IN` for the registered
   stages) reflects how the pass walks the tree at the time of writing. If upstream rewrites a pass to recurse the other
   way, update or add its `StageAnimator.register(...)` entry.
7. **Node id allocation.** Node keys are `s<id>` / `e<id>` from the per-method `CounterContainer`. If upstream stops
   making ids unique within a method, starts reusing them, or stops resetting them per method, keys collide.
   `DebugText.makeKeysUnique` keeps it from crashing, but nodes are then matched wrongly and the animations show
   unrelated nodes morphing into each other.
8. **When expressions exist.** `BasicBlockStatement` shows raw instructions while `exprents == null`, and the phase
   helpers assume expressions are built in `EXPRESSION_BUILDING`. If upstream builds them elsewhere (as
   `ProcessFinallyOld` already does internally), adjust the phase or the `EXPR_BUILD` style registration.
9. **Edge model changes.** `DebugJava.edges` and `headerInlays` read `StatEdge` types and the `explicit`, `labeled`,
   `closure` and `phantomContinue` fields. New edge types or flags need to be shown there.
10. **Build changes.** If upstream adds its own resources directory or restructures `sourceSets`, keep `resources` in
    `main`. If the runtime resource is missing from the jar, `ManimWriter` throws, the exporter logs a WARN, and no file
    is written. Decompilation itself isn't affected.
11. **Block boundaries.** `CfgDebugText.blockBoundaries` repeats the rules of `ControlFlowGraph.findStartInstructions`
    to point out which instructions end and start basic blocks. If upstream changes those rules, update it too.
12. **Opcode normalization.** The raw bytecode view isn't parsed from the class file again: `DebugJava.rawName` works
    out the class file form from the normalized instruction and its length (`iconst_<n>`, `<x>load_<n>`,
    `<x>store_<n>`, `goto_w`, `jsr_w`). If upstream normalizes more opcodes in `StructMethod.parseBytecode`, add them
    there.
13. **Substep labels.** `StageAnimator` rules also match substep labels (`"Basic blocks to statements"` is shown as a
    wide single step, `"Simplify stack expressions"` is split into change groups). Renaming the label in `DomHelper` or
    `StackVarsProcessor` silently drops the rule.
14. **Memory kept aside.** If upstream changes a pass to keep expressions outside of the tree for later (a new map,
    stack or list of pending values), they disappear from the animation until they're put back. Pass them as the
    memory of the substep. To find such cases, export the test classes and look for nodes that disappear and reappear
    within a stage, as described in "After each merge".

## After each merge

1. Every copy method calls `markCopy` (this prints nothing when all is well):
   ```sh
   for f in $(grep -rlE "(Exprent copy\(\)|Statement getSimpleCopy\(\))" src plugins/*/src/main); do
     n=$(grep -cE "(Exprent copy\(\)|Statement getSimpleCopy\(\))" "$f"); m=$(grep -c "markCopy(" "$f")
     [ "$n" -gt "$m" ] && echo "missing markCopy: $f"
   done
   ```
2. There's no `toJava` in the debug code: `grep -rn "toJava(" src/org/jetbrains/java/decompiler/util/debug` should
   find nothing.
3. Look for new `decompileRecord.add(` calls in `MethodProcessor` that should be `record(...)`, and for stage names that
   changed: `git diff <old-upstream>..<new-upstream> -- src/org/jetbrains/java/decompiler/main/rels/MethodProcessor.java`.
4. Look at what upstream added to nodes:
   `git diff <old-upstream>..<new-upstream> -- src/org/jetbrains/java/decompiler/modules/decompiler/exps src/org/jetbrains/java/decompiler/modules/decompiler/stats`.
   Check new fields and classes against points 1 and 2 above.
5. Run the tests:
   ```sh
   JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew --no-daemon -Pkotlin.compiler.execution.strategy=in-process \
     test --tests '*ManimExportTest' --tests '*StageDiffTest' :kotlin:test --tests '*KotlinManimExportTest'
   rm -rf .kotlin
   ```
   (The Kotlin compiler can't parse JDK 25's version string, hence JDK 21 and in-process compilation.)
   - `ManimExportTest.testDecompiledOutputUnchanged` decompiles several classes with and without the export and requires
     identical output. It's the main guard against side effects (point 4). Add test classes that cover new upstream
     features to its list.
   - It also checks that the generated file parses as Python and that the embedded JSON is valid (skipped if `python3`
     isn't installed).
6. Run the full suite and compare its failures with upstream's at the same commit. At `1060443b`, upstream already
   failed `TestSwitchPatternMatching13`–`16` and `TestSwitchPatternMatchingInstanceof4`.
7. Export the test classes and check that no node disappears and reappears within a stage (see point 14 above). The
   known cases are 4 nodes in `SimplifyStackVars`: method references that appear twice in the same tree
   (`TestMethodReferenceJ21/J25.test7`, `TestMethodReferenceSameName.foo`) and an if edge in
   `TestAssignmentInDoWhile.testPEArrayOr`:
   ```sh
   for f in $(find testData/classes -name '*.class' ! -name '*$*' | grep -v '/kt/\|/scala/\|/groovy/'); do
     rel=${f#testData/classes/*/}; out=sweep/$(echo "$f" | tr '/$' '__'); mkdir -p "$out"
     java -jar build/libs/vineflower-*-slim.jar --manim-export-target="${rel%.class}" --manim-export-dir="$out" \
       "$f" $(ls "${f%.class}"\$*.class 2>/dev/null) "$out" > /dev/null 2>&1
   done
   python3 scripts/manim_find_reappearing.py sweep
   ```
8. Render one scene to catch problems no test sees (bad layout, unreadable text, animations that skip or garble):
   ```sh
   java -jar build/libs/vineflower-*.jar --manim-export-target=pkg/TestClassLoop.testFinally --manim-export-dir=anim \
     testData/classes/java8/pkg/TestClassLoop.class out/
   manim -pql anim/TestClassLoop.py TestClassLoop_testFinally
   ```

## The Python runtime

The runtime doesn't depend on upstream Vineflower, but it does depend on manim CE; it was tested with **0.22.1**.
It relies on `Text(..., disable_ligatures=True)` keeping one sub-mobject per non-space glyph (tokens are cut out of
lines by glyph index), on `manimpango.list_fonts()` for choosing a font, and on `ReplacementTransform`,
`TransformFromCopy` and `z_index`. Re-render a scene after upgrading manim.

The JSON format between `ManimWriter` and the runtime isn't versioned. If you change one side, change the other in the
same commit. The runtime is copied into every generated file, so old files keep working.

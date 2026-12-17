# Manim export of the decompilation steps

Vineflower can export a Python file for [manim](https://www.manim.community/) that animates how a class or a method is
decompiled, stage by stage. This is a debugging and teaching aid; it doesn't change the decompiled output.

## Usage

```
java -jar vineflower.jar --manim-export-target=pkg/TestClass --manim-export-dir=anim TestClass.class out/
manim -pql anim/TestClass.py TestClass_someMethod
```

Long scenes render much faster in parallel. `scripts/manim_render_chunks.py` splits a scene into chunks of stages,
renders them in separate manim processes and joins them into one video:

```
python3 scripts/manim_render_chunks.py anim/TestClass.py TestClass_someMethod out.mp4 --quality h --jobs 6
```

The target may be a class (`pkg/TestClass`), a method name (`pkg/TestClass.someMethod`), or a method name and descriptor
(`pkg/TestClass.someMethod(I)V`). Without slashes, dots are package separators, unless that names no class: then the
last part is a method name (`TestClass.someMethod`, for a class in the default package). Nested classes can be targeted by their own name (`pkg/TestClass$Inner`), which includes the classes nested in them.

The generated file contains one scene per method (`<Class>_<method>`), covering every stage of `MethodProcessor` from
the raw bytecode to the final `toJava` output, and
one scene for the class (`<Class>_class`), covering the class-wide stages that run after all methods have been
decompiled (nested class processing, late switch processing, initializer extraction, enum processing...). The file
lists its scenes at the top.

## What is shown

Nodes are shown through `toDebugJava(DecompilePhase)` rather than `toJava`. `toJava` performs decompilation logic of
its own (picking casts, constant representations, names, imports...), so its output isn't a faithful representation
of what the statement and exprent tree stores. `toDebugJava` writes exactly what the node stores, with full
parenthesization, and returns a `DebugText`: a tree of text pieces, child nodes and inlay hints.

Data that isn't part of the Java representation is shown as color-coded inlay hints, but only when it's relevant to the
current phase. Data is relevant if it isn't guaranteed to be the same on all such nodes in that phase, and it may be used
in this or a later phase (including `toJava`). For example, variable versions are only shown while SSA forms are in
use, and statement ids are only shown until labels are final.

| Color     | Kind   | Examples                                                   |
|-----------|--------|------------------------------------------------------------|
| grey      | `ID`   | statement ids, bytecode offsets, decompiler variable names |
| purple    | `SSA`  | variable versions                                          |
| teal      | `TYPE` | constant types, variable types                             |
| orange    | `FLOW` | edge targets, `implicit` jumps, exception edges            |
| yellow    | `FLAG` | stack variables, phantom statements, negated ifs           |
| blue      | `META` | invocation types, bootstrap methods, lambdas               |

Variables are shown with their name from the local variable table when they have one; the name the decompiler uses
for them at that point (such as `var5`) is then shown as an inlay.

The phases are defined in `DecompilePhase`. `DecompileRecord.setPhase` switches between them, and the switch shows up
as a quick inlay change, not as a stage.

## How it works

1. `DecompileRecord` notifies a `DecompileStageListener` of every stage, including stages that were attempted but
   didn't change anything (`DecompileRecord.record`). `ManimExporter` attaches the listeners for the targeted class.
2. Each stage is snapshotted as a `DebugText` tree. Node keys come from statement/exprent ids. Copies keep their
   identity through a copy lineage (`Exprent.markCopy`, `Statement.markCopy`), so a copied node animates out of its
   source instead of fading in.
3. `StageDiff` compares consecutive snapshots by key, and splits the changes into independent groups. A group is applied
   at a time, so that two unrelated transformations are never animated at once. The groups are ordered like the stage
   applies them: inside out by default (most passes recurse into children before processing the parent), or outside
   in for stages registered as such in `StageAnimator`. Every intermediate frame is checked to be consistent (a node
   that is in both snapshots is shown in every frame, other nodes exactly while their group is or isn't applied), and
   groups that would make a node disappear and come back later are merged. A node moved into a new node is one change
   with it.
4. `ManimWriter` writes the frames and steps as JSON into a copy of the runtime (`manim_runtime.py`), which renders
   the text, matches tokens by node key between frames and animates them.

Before the statement tree exists, the method is shown as bytecode and then as a control flow graph (`CfgDebugText`):
the raw instructions, the opcode normalization done while parsing (`iload_1` to `iload 1`), the basic blocks with their
successors and exception ranges, and each control flow graph pass. Instructions are keyed by their offset and blocks by
their id, so they can be followed into the basic block statements. Statement building (`DomHelper.parseGraph`) is then
shown statement by statement.

Some stages do many independent things in one call. Statement building, expression building and stack variable
simplification report *substeps* (`DecompileRecord.substep`), intermediate states which are shown one at a time,
faster than stages, with a label below the stage title. Each substep is a single operation, shown as one step (unless a
`StageAnimator` rule for its label says otherwise). SSA versions are hidden in substeps, as they only exist temporarily
within the stage. Stages on the control flow graph (`RemoveGotos`, `RemoveCircularRanges`, `RestorePopRanges`,
`InsertEmptyHandlerBlocks`, `MergeBasicBlocks`) report substeps with `DecompileRecord.graphSubstep`, and finally
processing reports each copy of the finally code it removes. While statements are built (the structuring phase), blocks
are always shown as their instructions: finally processing builds expressions only to analyse the code, and they are
thrown away when the statements are built again from the graph. An if or a switch without a condition expression
(always while statements are built) is shown as its keyword followed by its whole head block in parentheses
(`if ( block {...} ) {`), the head being its condition; edges into it point at the keyword. An if without an else,
whose head lost its edge to the code after it when the if was built, shows that edge with the other edges of the head,
as `else→`. Blocks removed from the
graph are shown empty, marked "removed from graph". Other stages, such as `CleanupEdges` and `IdentifyLabels`, which redo the same bookkeeping on every
main loop iteration, are shown as a single step.

Before expressions exist (on the control flow graph and while statements are built), edges are also drawn as arrows,
besides their inlays (`→B4`, `exc→#9`): left from the line of the edge, up or down, then right into the line of the
target's id (`_layout_arrows` in the runtime). Exception edges have their own color. The vertical part of an arrow is
as far right as the text of the lines it spans allows, so arrows within indented code stay in its indentation, and
arrows that would overlap are put in different columns (a few greedy orders are tried, and the layout needing the
narrowest gutter is kept). The ends of the arrows on a line are spread evenly over its height (one at 1/2, two at 1/3
and 2/3...): ends going up above ends going down, ordered so that no horizontal part crosses another arrow's vertical
part. A gutter left of the code makes room for the arrows that don't fit in the indentation; it is as wide as any frame
needs, and closes when expressions are built. Edges in folded lines start or end at their `// ...` line. When a cause
points at an edge, its arrow is highlighted too. So that returns, throws and breaks out of the method point somewhere,
the exit block of the control flow graph and the dummy exit statement are shown as `<exit>` while edges lead to them.

Expression building (`ProcessStatement`) is shown one instruction at a time: the values the instruction pops move from
the stack into the expression it builds, which rises out of the instruction, then the value it pushes moves onto the
stack. Inlay hints travel with the tokens of their node, rigidly on the same path (`_follow_path` in the runtime). In
general, a copy of a node that only appears in the same step is animated after the rest of the step, out of that node.

### Causes

When it isn't obvious why a transformation was done, the step first points out what it was based on (its *causes*),
with an explanation in place of the step label, and then applies it under the step label (e.g. "Found
CatchStatement"). For example, before statement building creates
an if statement, the conditional jump ending its head block and the two edges leaving it are highlighted; before a
try/catch is created, the exception edges into its handlers; before a block is merged into another, the single edge
between them. A substep passes its causes with `DecompileRecord.substep(mt, stat, name, causes)` (or
`graphSubstep(name, graph, causes)`), built with `DebugCause` before the transformation, while the edges they point at
still exist. A cause is a list of node keys; `key⟨text⟩` selects a single inlay hint of a node, such as an edge. The
lines of the causes are kept in view, and never folded, while the step plays. Stages that only point out nodes before
they run (such as `ConnectDummyExit` and `BuildControlFlowGraph`) pass them as marks to `DecompileRecord.graph`.

Causes are reported by statement building (each statement type), the control flow graph passes (`RemoveGotos`' empty
blocks, `RemoveCircularRanges`, `InsertEmptyHandlerBlocks`, `MergeBasicBlocks`), finally processing (the finally code,
and each copy of it) and loop enhancement (while and for loops).

Before expressions exist (on the control flow graph and while statements are built), each transformation is followed
by a short pause (`RESULT_HOLD`), so that what was made can be seen before the next one starts.

A stage, or a part of a stage, that only changes inlay hints (such as `ConnectDummyExit` adding the edges to the exit
block, or `ClearStatements` dropping the exception edges, which statements only keep while they are built) is shown as
a single step: these are related bookkeeping, not separate transformations.

Stack variable simplification shows each inlining in two substeps: "Use stored values" moves the values waiting to be
inlined into the expression that uses them, then "Inline stack variable" stores the result for later (or inlines it).
The `++`/`--` detection between its rounds is the `FindPPandMM` stage.

### Memory

A stage that holds expressions outside of the statement tree for later shows them in a panel on the right of the code,
so that they don't disappear and reappear out of nowhere. Values move from the code into the panel and back. Substeps
pass the memory along with the tree (`DecompileRecord.substep(mt, stat, name, title, memory)`):

- `stack`, while expressions are built: the expression stack, then the stacks that blocks waiting to be processed
  start with (labelled with the block).
- `values to inline`, while stack variables are simplified: the values assigned to variables, waiting to be inlined
  into their uses (labelled with the variable and its version). A value is used up once a copy of it is shown.

All Java test classes were checked for nodes that disappear and reappear within a stage
(`scripts/manim_find_reappearing.py`). The remaining cases are method references that appear twice in the same tree
(`TestMethodReferenceJ21.test7`, `TestMethodReferenceSameName.foo`) and the edge of an if statement that is briefly
replaced by a branch (`TestAssignmentInDoWhile.testPEArrayOr`).

The last stage, `toJava`, compares the final debug text with the real `toJava` output (casts, generics, names, imported
type names...) token by token (`JavaDiff`), and applies the differences one region at a time, from top to bottom.

The runtime finds the lines a step changes by comparing the two frames line by line. It scrolls them into view,
horizontally too when the change is past the right edge, and highlights them. When they are taller than the screen, it
temporarily replaces the runs of unchanged lines between them (lines that only changed their indentation count as
unchanged) with `// ...`, keeping two lines of context around each change and the headers of the blocks it is in
(`FOLD_CONTEXT`, `FOLD_HEADERS`), and, while arrows are shown, the other ends of the arrows of the changed lines, before
and after the step, and zooms out if that's still not enough. Consecutive steps that both need this go straight
from one compacted view to the next. A `// ...` only ever moves with the lines it stands for (the same nodes): one
that stands for other lines fades out, and a new one fades in. Steps that fit on screen are shown as they are.

Stages that didn't change anything flick by quickly, and stages that did change something pause before and after their
animation. The stage name is shown at the top of the screen, with a short description of what the stage does below it
(`StageDescriptions`). The first time a stage with a given description changes the code, the animation pauses a moment
longer so it can be read. A phase change that changes what is displayed is shown with the phase as its title. Some
stages are paced differently (`StageAnimator.registerPace`): `RemoveGotos` is faster, and the substeps of
`BuildStatements`, `ProcessStatement` and `SimplifyStackVars` slower (their other steps keep the normal speed).

Before the control flow graph is built, the instructions that end a basic block (jumps, switches, returns, throws) and
those that start one (jump targets, try/catch boundaries) are pointed out (`CfgDebugText.blockBoundaries`, shown as
"mark" steps).

## Extending

- New statement types should override `Statement.appendDebugBody`, and new exprent types `Exprent.toDebugJava`. The
  defaults write a generic representation from the node's children. Never call `toJava` from these methods.
- New `copy()`/`getSimpleCopy()` implementations should return `markCopy(copy)`.
- Stage-specific animations are registered in `StageAnimator.register(stageNameRegex, style, order, singleStep, wide)`.
  The style is implemented in `DecompilationScene._play_one` in the runtime. Rules match substep labels too.
- New stages should get a description: `StageDescriptions.register(stageNameRegex, "What it does")`, one line of
  about 70 characters at most.
- A transformation whose reason isn't visible should report its causes (see [Causes](#causes)), computed with
  `DebugCause` before the transformation.
- A pass that does many independent transformations can call `DecompileRecord.substep(mt, stat, "Description")` after
  each one (`decompileRecord.graphSubstep("Description", graph)` for passes on the control flow graph). It costs a thread local lookup when nothing is recorded. If the pass keeps expressions aside to use them
  later, pass them as the memory (`DecompileRecord.substep(mt, stat, name, title, () -> items)`) so they stay on screen.

## Limitations

- Statement building is shown for the first parse only. The re-parses after finally processing replace the whole tree.
- Kotlin and other language plugins aren't supported. Exporting their classes doesn't crash, but there's no guarantee
  of what the output looks like.

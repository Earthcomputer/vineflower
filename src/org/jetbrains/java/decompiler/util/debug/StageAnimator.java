package org.jetbrains.java.decompiler.util.debug;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Registry of how decompilation stages are animated: the animation style used by the Python runtime, and the order in
 * which the independent change groups of a stage are applied (which should match the order the stage really applies
 * its transformations in).
 */
public final class StageAnimator {
  /** The generic animation: tokens matched by node identity move/transform, others fade. */
  public static final String GENERIC = "generic";
  /** Stack variable inlining: moved expressions are highlighted and fly along an arc into their use site. */
  public static final String STACK_INLINE = "stack_inline";
  /** Only inlay hints changed: text stays still while the inlays cross-fade and pulse. */
  public static final String INLAY_ONLY = "inlay_only";
  /** Expression building: each basic block's instructions morph into expressions, one block at a time. */
  public static final String EXPR_BUILD = "expr_build";

  /**
   * The default group order. Most passes recurse into children before processing the parent statement
   * (e.g. {@code IfHelper.mergeAllIfs}, {@code InlineSingleBlockHelper}, {@code MergeHelper.enhanceLoops},
   * {@code EliminateLoopsHelper}, {@code LoopExtractHelper}).
   */
  public static final StageDiff.GroupOrder DEFAULT_ORDER = StageDiff.GroupOrder.INSIDE_OUT;

  /**
   * @param singleStep whether all changes of the stage are shown in a single step, instead of one change group at a
   *                   time. For substeps that are a single operation, and bookkeeping stages that change many unrelated
   *                   places in the same uniform way.
   * @param wide       whether the single step changes the whole method (it is then never zoomed out to fit)
   */
  public record Rule(Pattern pattern, @Nullable String style, StageDiff.@Nullable GroupOrder order, boolean singleStep, boolean wide) {
  }

  private static final List<Rule> RULES = new ArrayList<>();
  /**
   * @param substepsOnly whether the pace only applies to the substeps of the stage (its main work, e.g. one instruction
   *                     at a time), and not to the changes the stage makes at its end
   */
  private record Pace(Pattern pattern, double pace, boolean substepsOnly) {
  }

  private static final List<Pace> PACES = new ArrayList<>();

  static {
    // Uniform changes to every instruction
    register("NormalizeOpcodes", null, null, true, true);
    register("BuildControlFlowGraph", null, null, true, true);
    // Substeps of BuildStatements, each a single operation on the statement graph. Shown as one step each, as they
    // move statements around (into new statements) that would otherwise be split into many steps.
    register("Found .*|Isolate subgraph|Unwrap (sub)?graph|Split irreducible node|Lower continue labels|Condense sequences|Build synchronized", null, null, true, false);
    // The first substep of BuildStatements: every basic block of the control flow graph becomes a statement
    register("Basic blocks to statements", null, null, true, true);
    // A single stack variable inlined into its use
    register("Inline stack variable", null, null, true, false);
    // A whole iteration of simplifications, over the whole method
    register("Simplify stack expressions", null, null, false, false);
    // Passes that walk the tree top-down, or in flattened (document) order
    register("ProcessStatement", EXPR_BUILD, StageDiff.GroupOrder.OUTSIDE_IN);
    register("SimplifyStackVars(_PPMM_\\d+)?", STACK_INLINE, StageDiff.GroupOrder.OUTSIDE_IN);
    register("SetVarVersions(_PPMM_\\d+)?", INLAY_ONLY, StageDiff.GroupOrder.OUTSIDE_IN);
    register("CondenseSequences(_\\d+)?", null, StageDiff.GroupOrder.OUTSIDE_IN);
    // Edge bookkeeping: CleanupEdges marks every jump as explicit and labeled (and moves some closures), IdentifyLabels
    // then decides again which jumps need to be explicit and labeled. Shown at once, as they redo the same work every
    // main loop iteration.
    register("CleanupEdges", INLAY_ONLY, StageDiff.GroupOrder.OUTSIDE_IN, true, true);
    register("IdentifyLabels", INLAY_ONLY, StageDiff.GroupOrder.OUTSIDE_IN, true, true);
    register("IdentifySecondary", null, StageDiff.GroupOrder.OUTSIDE_IN);
    register("SetVarDefinitions", null, StageDiff.GroupOrder.OUTSIDE_IN);
    register("UpdateAssignments", null, StageDiff.GroupOrder.OUTSIDE_IN);
    // The statements are built again from scratch: one change of the whole method
    register("ProcessFinally_\\d+", null, StageDiff.GroupOrder.OUTSIDE_IN, true, true);
    // Finally processing changes the graph (its substeps), and the statements are then built again from the graph
    register("ReplaceContinues", null, StageDiff.GroupOrder.OUTSIDE_IN);

    // Removing gotos is routine and has many steps; building statements and expressions is what the video is about
    registerPace("RemoveGotos", 0.4, false);
    registerPace("BuildStatements", 1.7, true);
    registerPace("ProcessStatement", 1.7, true);
    registerPace("SimplifyStackVars(_PPMM_\\d+)?", 1.4, true);
  }

  /**
   * Sets how fast the stages whose name fully matches the given regex are animated: 1 is the normal speed, 2 takes
   * twice as long and 0.5 half as long. Later registrations take precedence.
   */
  public static synchronized void registerPace(String regex, double pace, boolean substepsOnly) {
    PACES.add(0, new Pace(Pattern.compile(regex), pace, substepsOnly));
  }

  /**
   * The pace of a step of a stage.
   *
   * @param substep whether the step belongs to a substep of the stage
   */
  public static synchronized double paceFor(String stageName, boolean substep) {
    for (Pace pace : PACES) {
      if (pace.pattern().matcher(stageName).matches()) {
        return substep || !pace.substepsOnly() ? pace.pace() : 1.0;
      }
    }
    return 1.0;
  }

  private StageAnimator() {
  }

  /**
   * Registers a rule for stages whose name fully matches the given regex. Later registrations take precedence.
   *
   * @param style the animation style, or null for the generic style
   * @param order the group order, or null for the default order
   */
  public static synchronized void register(String regex, @Nullable String style, StageDiff.@Nullable GroupOrder order) {
    register(regex, style, order, false, false);
  }

  /**
   * See {@link #register(String, String, StageDiff.GroupOrder)}.
   *
   * @param singleStep whether all changes of the stage are shown in a single step
   * @param wide       whether that single step changes the whole method
   */
  public static synchronized void register(String regex, @Nullable String style, StageDiff.@Nullable GroupOrder order, boolean singleStep, boolean wide) {
    RULES.add(0, new Rule(Pattern.compile(regex), style, order, singleStep, wide));
  }

  private static synchronized @Nullable Rule find(String stageName) {
    for (Rule rule : RULES) {
      if (rule.pattern().matcher(stageName).matches()) {
        return rule;
      }
    }
    return null;
  }

  public static String styleFor(String stageName) {
    Rule rule = find(stageName);
    return rule == null || rule.style() == null ? GENERIC : rule.style();
  }

  public static boolean singleStepFor(String stageName) {
    Rule rule = find(stageName);
    return rule != null && rule.singleStep();
  }

  /**
   * Whether a substep is shown as a single step. Substeps are single operations unless a rule for their name says
   * otherwise.
   */
  public static boolean substepSingleStepFor(String substepName) {
    Rule rule = find(substepName);
    return rule == null || rule.singleStep();
  }

  public static boolean wideFor(String stageName) {
    Rule rule = find(stageName);
    return rule != null && rule.singleStep() && rule.wide();
  }

  public static StageDiff.GroupOrder orderFor(String stageName) {
    Rule rule = find(stageName);
    return rule == null || rule.order() == null ? DEFAULT_ORDER : rule.order();
  }
}

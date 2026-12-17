package org.jetbrains.java.decompiler.debug;

import org.jetbrains.java.decompiler.util.debug.DebugFrame;
import org.jetbrains.java.decompiler.util.debug.DebugText;
import org.jetbrains.java.decompiler.util.debug.InlayKind;
import org.jetbrains.java.decompiler.util.debug.StageDiff;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

public class StageDiffTest {
  private static DebugText node(String key, String text) {
    return new DebugText(key, DebugText.NodeKind.OTHER, key, List.of()).text(text);
  }

  private static DebugText root(DebugText... items) {
    DebugText root = new DebugText("root", DebugText.NodeKind.OTHER, "root", List.of());
    root.text("{").nl();
    root.list(List.of(items), "", ";", true, 1);
    root.text("}").nl();
    return root;
  }

  private static String text(DebugText tree) {
    return DebugFrame.flatten(tree).text();
  }

  @Test
  public void testUnchanged() {
    StageDiff diff = new StageDiff(root(node("a", "a"), node("b", "b")), root(node("a", "a"), node("b", "b")));
    assertFalse(diff.hasChanges());
    assertTrue(diff.steps(StageDiff.GroupOrder.INSIDE_OUT).isEmpty());
  }

  @Test
  public void testIndependentModificationsAreSeparateSteps() {
    DebugText before = root(node("a", "a"), node("b", "b"));
    DebugText after = root(node("a", "a2"), node("b", "b2"));
    StageDiff diff = new StageDiff(before, after);
    assertEquals(2, diff.groupCount());

    List<StageDiff.Step> steps = diff.steps(StageDiff.GroupOrder.INSIDE_OUT);
    assertEquals(2, steps.size());
    assertEquals("{\n    a2;\n    b;\n}\n", text(steps.get(0).frame()));
    assertEquals("{\n    a2;\n    b2;\n}\n", text(steps.get(1).frame()));
    assertEquals(Set.of("a"), steps.get(0).focus());
  }

  @Test
  public void testIndependentListRemovals() {
    DebugText before = root(node("a", "a"), node("b", "b"), node("c", "c"));
    DebugText after = root(node("b", "b"));
    StageDiff diff = new StageDiff(before, after);
    assertEquals(2, diff.groupCount());

    List<StageDiff.Step> steps = diff.steps(StageDiff.GroupOrder.INSIDE_OUT);
    assertEquals(2, steps.size());
    assertEquals("{\n    b;\n    c;\n}\n", text(steps.get(0).frame()));
    assertEquals("{\n    b;\n}\n", text(steps.get(1).frame()));
  }

  @Test
  public void testMoveIntoNewNodeIsOneStep() {
    // b and c are moved into a new node, while a changes independently: b and c must never disappear on their own
    DebugText before = root(node("a", "a"), node("b", "b"), node("c", "c"));
    DebugText wrapper = new DebugText("w", DebugText.NodeKind.OTHER, "w", List.of());
    wrapper.text("w {").nl();
    wrapper.list(List.of(node("b", "b"), node("c", "c")), "", ";", true, 1);
    wrapper.text("}");
    DebugText after = root(node("a", "a2"), wrapper);

    List<StageDiff.Step> steps = new StageDiff(before, after).steps(StageDiff.GroupOrder.INSIDE_OUT);
    for (StageDiff.Step step : steps) {
      String text = text(step.frame());
      assertTrue(text.contains("b;") && text.contains("c;"), text);
    }
    assertEquals(2, steps.size());
  }

  @Test
  public void testNestedOrder() {
    // Both the outer node's own text and its child change, independently
    DebugText outerBefore = node("outer", "outer(");
    outerBefore.child(node("inner", "x"), 0).text(")");
    DebugText outerAfter = node("outer", "OUTER(");
    outerAfter.child(node("inner", "y"), 0).text(")");

    StageDiff diff = new StageDiff(root(outerBefore), root(outerAfter));
    assertEquals(2, diff.groupCount());

    List<StageDiff.Step> insideOut = diff.steps(StageDiff.GroupOrder.INSIDE_OUT);
    assertEquals("{\n    outer(y);\n}\n", text(insideOut.get(0).frame()));

    List<StageDiff.Step> outsideIn = diff.steps(StageDiff.GroupOrder.OUTSIDE_IN);
    assertEquals("{\n    OUTER(x);\n}\n", text(outsideIn.get(0).frame()));
  }

  @Test
  public void testMoveBetweenSingleSlotsIsOneGroup() {
    // x moves from the assignment into the use site, and the assignment is removed: one transformation
    DebugText assign = node("assign", "t = ");
    assign.child(node("x", "x"), 0);
    DebugText use = node("use", "use(");
    use.child(node("t", "t"), 0).text(")");
    DebugText before = root(assign, use);

    DebugText use2 = node("use", "use(");
    use2.child(node("x", "x"), 0).text(")");
    DebugText unrelated = node("other", "other");
    DebugText unrelated2 = node("other", "other2");

    StageDiff diff = new StageDiff(root(assign, use, unrelated), root(use2, unrelated2));
    assertEquals(2, diff.groupCount());
    List<StageDiff.Step> steps = diff.steps(StageDiff.GroupOrder.OUTSIDE_IN);
    assertEquals(2, steps.size());
    assertEquals("{\n    use(x);\n    other;\n}\n", text(steps.get(0).frame()));
    assertTrue(steps.get(0).focus().containsAll(Set.of("assign", "use", "x", "t")));
  }

  @Test
  public void testInlayOnlyChange() {
    DebugText a = node("a", "a");
    DebugText a2 = node("a", "a").inlay(InlayKind.SSA, "v1");
    StageDiff diff = new StageDiff(root(a), root(a2));
    assertEquals(1, diff.groupCount());
    assertEquals(Set.of("a"), diff.modified());
  }

  @Test
  public void testDuplicateKeysMadeUnique() {
    DebugText shared = node("x", "x");
    DebugText tree = root(shared, node("x", "x"));
    tree.makeKeysUnique();
    // Must not throw on duplicate keys
    StageDiff diff = new StageDiff(tree, tree);
    assertFalse(diff.hasChanges());
  }
}

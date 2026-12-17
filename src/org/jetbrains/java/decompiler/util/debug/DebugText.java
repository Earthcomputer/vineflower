package org.jetbrains.java.decompiler.util.debug;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.java.decompiler.main.decompiler.CancelationManager;
import org.jetbrains.java.decompiler.modules.decompiler.StatEdge;
import org.jetbrains.java.decompiler.modules.decompiler.exps.Exprent;
import org.jetbrains.java.decompiler.modules.decompiler.stats.Statement;

import java.util.*;

/**
 * A faithful, structured textual representation of a decompiler node, produced by {@code toDebugJava}.
 * <p>
 * Unlike {@link org.jetbrains.java.decompiler.util.TextBuffer}, this has no side effects on the decompiler state (no
 * imports, no bytecode mapping), and keeps the tree structure of the nodes: each node's text is a list of
 * {@link Piece}s, which are either literal text, newlines, inlay hints, or references to child nodes. Flattening a
 * tree of these produces text with node spans and inlay hints at particular offsets (see {@link DebugFrame}).
 */
public final class DebugText {
  public static final String INDENT = "    ";

  private static final ThreadLocal<String> KEY_PREFIX = ThreadLocal.withInitial(() -> "");

  public enum NodeKind {
    STAT, EXPR, CLASS, METHOD, FIELD, OTHER
  }

  public sealed interface Piece permits Literal, Newline, Inlay, Child, ListOf {
  }

  public record Literal(String text) implements Piece {
  }

  public static final class Newline implements Piece {
    public static final Newline INSTANCE = new Newline();

    private Newline() {
    }

    @Override
    public String toString() {
      return "\\n";
    }
  }

  public record Inlay(InlayKind kind, String text) implements Piece {
  }

  /**
   * A single child slot. Replacing the child in a single slot counts as a modification of the parent.
   */
  public record Child(DebugText node, int indent) implements Piece {
  }

  /**
   * A list of children. Adding, removing or reordering list items does not count as a modification of the parent's own
   * content, which allows independent changes to items of the same list to be animated separately.
   *
   * @param separator    text placed between two consecutive items
   * @param itemSuffix   text placed after every item (e.g. ";" for expression statements)
   * @param newlineAfter whether a newline is placed after every item (after the suffix)
   * @param indent       the indentation increase for the items
   */
  public record ListOf(List<DebugText> items, String separator, String itemSuffix, boolean newlineAfter, int indent) implements Piece {
  }

  String key;
  public final NodeKind kind;
  public final String label;
  public final List<String> lineage;
  public final List<Piece> pieces = new ArrayList<>();

  public DebugText(String key, NodeKind kind, String label, List<String> lineage) {
    this.key = key;
    this.kind = kind;
    this.label = label;
    this.lineage = lineage;
  }

  // *****************************************************************************
  // node creation
  // *****************************************************************************

  public static DebugText forStatement(Statement stat) {
    List<String> lineage = new ArrayList<>();
    for (int id : stat.getCopyLineage()) {
      lineage.add(statKey(id));
    }
    return new DebugText(statKey(stat.id), NodeKind.STAT, stat.getClass().getSimpleName(), lineage);
  }

  public static DebugText forExprent(Exprent expr) {
    List<String> lineage = new ArrayList<>();
    for (int id : expr.getCopyLineage()) {
      lineage.add(exprKey(id));
    }
    return new DebugText(exprKey(expr.id), NodeKind.EXPR, expr.getClass().getSimpleName(), lineage);
  }

  public static DebugText forOther(String rawKey, NodeKind kind, String label) {
    return new DebugText(KEY_PREFIX.get() + rawKey, kind, label, List.of());
  }

  public static String statKey(int id) {
    return KEY_PREFIX.get() + "s" + id;
  }

  public static String exprKey(int id) {
    return KEY_PREFIX.get() + "e" + id;
  }

  /**
   * Runs the given action with a prefix applied to all node keys created on this thread. Used for class level texts,
   * as statement and exprent ids are only unique per method.
   */
  public static <T> T withKeyPrefix(String prefix, java.util.function.Supplier<T> action) {
    String old = KEY_PREFIX.get();
    KEY_PREFIX.set(old + prefix);
    try {
      return action.get();
    } finally {
      KEY_PREFIX.set(old);
    }
  }

  /**
   * Safely produces the debug text of an exprent. Never throws (except for cancellation): errors are rendered into the
   * text instead, so that recording never crashes decompilation.
   */
  public static DebugText of(@Nullable Exprent expr, DecompilePhase phase) {
    if (expr == null) {
      return null;
    }
    try {
      DebugText text = expr.toDebugJava(phase);
      if (text == null) {
        return errorNode(exprKey(expr.id), "null debug text");
      }
      return text;
    } catch (CancelationManager.CanceledException e) {
      throw e;
    } catch (Throwable t) {
      return errorNode(exprKey(expr.id), t.toString());
    }
  }

  /**
   * Safely produces the debug text of a statement. See {@link #of(Exprent, DecompilePhase)}.
   */
  public static DebugText of(@Nullable Statement stat, DecompilePhase phase) {
    return of(stat, phase, Set.of());
  }

  public static DebugText of(@Nullable Statement stat, DecompilePhase phase, Collection<StatEdge> excludedEdges) {
    if (stat == null) {
      return null;
    }
    try {
      DebugText text = stat.toDebugJava(phase, excludedEdges);
      if (text == null) {
        return errorNode(statKey(stat.id), "null debug text").nl();
      }
      return text;
    } catch (CancelationManager.CanceledException e) {
      throw e;
    } catch (Throwable t) {
      return errorNode(statKey(stat.id), t.toString()).nl();
    }
  }

  private static DebugText errorNode(String key, String message) {
    DebugText text = new DebugText(key, NodeKind.OTHER, "Error", List.of());
    text.text("<error>").inlay(InlayKind.FLAG, message);
    return text;
  }

  // *****************************************************************************
  // building
  // *****************************************************************************

  public DebugText text(String str) {
    if (str == null) {
      str = "null";
    }

    int start = 0;
    for (int i = 0; i < str.length(); i++) {
      if (str.charAt(i) == '\n') {
        appendLiteral(str.substring(start, i));
        nl();
        start = i + 1;
      }
    }
    appendLiteral(str.substring(start));
    return this;
  }

  public DebugText text(Object obj) {
    return text(String.valueOf(obj));
  }

  private void appendLiteral(String str) {
    if (str.isEmpty()) {
      return;
    }
    str = str.replace("\r", "\\r").replace("\t", "\\t");
    // Merge consecutive literals to keep signatures stable
    if (!pieces.isEmpty() && pieces.get(pieces.size() - 1) instanceof Literal last) {
      pieces.set(pieces.size() - 1, new Literal(last.text() + str));
    } else {
      pieces.add(new Literal(str));
    }
  }

  public DebugText nl() {
    pieces.add(Newline.INSTANCE);
    return this;
  }

  /**
   * Adds a newline only if the text doesn't already end with one.
   */
  public DebugText ensureNl() {
    if (!isAtLineStart() || (!pieces.isEmpty() && pieces.get(pieces.size() - 1) instanceof Inlay)) {
      nl();
    }
    return this;
  }

  public boolean endsWithNewline() {
    if (pieces.isEmpty()) {
      return false;
    }
    return endsWithNewline(pieces.get(pieces.size() - 1));
  }

  private static boolean endsWithNewline(Piece last) {
    if (last instanceof Newline) {
      return true;
    } else if (last instanceof Child child) {
      return child.node().endsWithNewline();
    } else if (last instanceof ListOf list) {
      if (list.newlineAfter()) {
        return !list.items().isEmpty();
      }
      return !list.items().isEmpty() && list.itemSuffix().isEmpty() && list.items().get(list.items().size() - 1).endsWithNewline();
    }
    return false;
  }

  public DebugText inlay(InlayKind kind, String text) {
    pieces.add(new Inlay(kind, text));
    return this;
  }

  /**
   * Appends an inlay at the end of the last line of this node (before its final line break), or on a line of its own
   * if the node doesn't end with a line break of its own.
   */
  public DebugText inlayOnLastLine(InlayKind kind, String text) {
    if (!pieces.isEmpty() && pieces.get(pieces.size() - 1) instanceof Newline) {
      pieces.add(pieces.size() - 1, new Inlay(kind, text));
      return this;
    }
    ensureNl();
    return inlay(kind, text).nl();
  }

  public DebugText inlayIf(boolean condition, InlayKind kind, String text) {
    if (condition) {
      inlay(kind, text);
    }
    return this;
  }

  public DebugText child(@Nullable DebugText node, int indent) {
    if (node == null) {
      return text("<null>");
    }
    pieces.add(new Child(node, indent));
    return this;
  }

  /**
   * Appends an exprent in a single slot. Null exprents are rendered as {@code <null>}.
   */
  public DebugText expr(@Nullable Exprent expr, DecompilePhase phase) {
    return child(of(expr, phase), 0);
  }

  /**
   * Appends a statement in a single slot, as a block of lines with the given additional indentation.
   */
  public DebugText stat(@Nullable Statement stat, DecompilePhase phase, int indent) {
    return stat(stat, phase, indent, Set.of());
  }

  /**
   * Appends a statement in a single slot, excluding some of its successor edges, which the caller writes itself.
   */
  public DebugText stat(@Nullable Statement stat, DecompilePhase phase, int indent, Collection<StatEdge> excludedEdges) {
    ensureLineStart();
    if (stat == null) {
      return text("<null>").nl();
    }
    return child(of(stat, phase, excludedEdges), indent);
  }

  /**
   * Appends a comma separated (or custom separated) inline list of exprents.
   */
  public DebugText exprs(List<? extends Exprent> exprs, String separator, DecompilePhase phase) {
    List<DebugText> items = new ArrayList<>();
    for (Exprent expr : exprs) {
      items.add(expr == null ? nullNode() : of(expr, phase));
    }
    pieces.add(new ListOf(items, separator, "", false, 0));
    return this;
  }

  /**
   * Appends a list of exprents, each on its own line and followed by a semicolon.
   */
  public DebugText exprLines(List<? extends Exprent> exprs, DecompilePhase phase, int indent) {
    ensureLineStart();
    List<DebugText> items = new ArrayList<>();
    for (Exprent expr : exprs) {
      items.add(expr == null ? nullNode() : of(expr, phase));
    }
    pieces.add(new ListOf(items, "", ";", true, indent));
    return this;
  }

  /**
   * Appends a list of statements, each as a block of lines.
   */
  public DebugText stats(List<? extends Statement> stats, DecompilePhase phase, int indent) {
    ensureLineStart();
    List<DebugText> items = new ArrayList<>();
    for (Statement stat : stats) {
      items.add(stat == null ? nullNode().nl() : of(stat, phase));
    }
    pieces.add(new ListOf(items, "", "", false, indent));
    return this;
  }

  /**
   * Appends an arbitrary list of child texts.
   */
  public DebugText list(List<DebugText> items, String separator, String itemSuffix, boolean newlineAfter, int indent) {
    if (newlineAfter || indent > 0) {
      ensureLineStart();
    }
    pieces.add(new ListOf(new ArrayList<>(items), separator, itemSuffix, newlineAfter, indent));
    return this;
  }

  private void ensureLineStart() {
    if (!isAtLineStart()) {
      nl();
    }
  }

  /**
   * Whether the next piece would be at the start of a line, ignoring inlays (which may precede the content of a line).
   */
  public boolean isAtLineStart() {
    for (int i = pieces.size() - 1; i >= 0; i--) {
      Piece piece = pieces.get(i);
      if (piece instanceof Inlay) {
        continue;
      }
      if (piece instanceof Newline) {
        return true;
      }
      if (piece instanceof Literal) {
        return false;
      }
      if (piece instanceof Child child && child.node().isBlank()) {
        continue;
      }
      if (piece instanceof ListOf list && list.items().stream().allMatch(DebugText::isBlank) && list.separator().isEmpty() && list.itemSuffix().isEmpty() && !list.newlineAfter()) {
        continue;
      }
      return endsWithNewline(piece);
    }
    return true;
  }

  /**
   * Whether this text contains no visible text (only inlays, or nothing at all).
   */
  public boolean isBlank() {
    for (Piece piece : pieces) {
      if (piece instanceof Literal || piece instanceof Newline) {
        return false;
      }
      if (piece instanceof Child child && !child.node().isBlank()) {
        return false;
      }
      if (piece instanceof ListOf list) {
        if (list.newlineAfter() && !list.items().isEmpty()) {
          return false;
        }
        if (!list.itemSuffix().isEmpty() && !list.items().isEmpty()) {
          return false;
        }
        for (DebugText item : list.items()) {
          if (!item.isBlank()) {
            return false;
          }
        }
      }
    }
    return true;
  }

  private static DebugText nullNode() {
    DebugText text = new DebugText(KEY_PREFIX.get() + "null#" + System.identityHashCode(new Object()), NodeKind.OTHER, "null", List.of());
    text.text("<null>");
    return text;
  }

  // *****************************************************************************
  // tree utilities
  // *****************************************************************************

  public String getKey() {
    return key;
  }

  /**
   * Iterates the direct children of this node, in order.
   */
  public List<DebugText> children() {
    List<DebugText> res = new ArrayList<>();
    for (Piece piece : pieces) {
      if (piece instanceof Child child) {
        res.add(child.node());
      } else if (piece instanceof ListOf list) {
        res.addAll(list.items());
      }
    }
    return res;
  }

  /**
   * Makes all keys in the tree unique. The same node may be reachable twice (e.g. shared exprent instances, or the
   * backing statement of a switch expression), in which case later occurrences get a suffix.
   * Null placeholder nodes get stable keys based on their parent.
   */
  public void makeKeysUnique() {
    Map<String, Integer> seen = new HashMap<>();
    makeKeysUnique(this, seen);
  }

  private static void makeKeysUnique(DebugText node, Map<String, Integer> seen) {
    int nullCount = 0;
    for (DebugText child : node.children()) {
      if (child.kind == NodeKind.OTHER && child.key.contains("null#")) {
        child.key = node.key + "/null" + (nullCount++);
      }
    }

    Integer count = seen.get(node.key);
    if (count == null) {
      seen.put(node.key, 1);
    } else {
      seen.put(node.key, count + 1);
      node.key = node.key + "~" + count;
      seen.put(node.key, 1);
    }

    for (DebugText child : node.children()) {
      makeKeysUnique(child, seen);
    }
  }

  /**
   * Removes all inlays of the given kind from this tree.
   */
  public void removeInlays(InlayKind kind) {
    pieces.removeIf(piece -> piece instanceof Inlay inlay && inlay.kind() == kind);
    for (DebugText child : children()) {
      child.removeInlays(kind);
    }
  }

  /**
   * The signature of this node's own content: all pieces, with single children replaced by their key and lists
   * replaced by their formatting only. Two versions of a node with equal signatures differ at most in their list
   * contents and descendants.
   */
  public String ownSignature() {
    StringBuilder sb = new StringBuilder();
    for (Piece piece : pieces) {
      if (piece instanceof Literal lit) {
        sb.append("T(").append(lit.text()).append(')');
      } else if (piece instanceof Newline) {
        sb.append("N");
      } else if (piece instanceof Inlay inlay) {
        sb.append("I(").append(inlay.kind()).append(':').append(inlay.text()).append(')');
      } else if (piece instanceof Child child) {
        sb.append("C(").append(child.node().key).append(',').append(child.indent()).append(')');
      } else if (piece instanceof ListOf list) {
        sb.append("L(").append(list.separator()).append(',').append(list.itemSuffix()).append(',')
          .append(list.newlineAfter()).append(',').append(list.indent()).append(')');
      }
    }
    return sb.toString();
  }

  /**
   * Returns a shallow copy of this node with the given pieces.
   */
  DebugText withPieces(List<Piece> newPieces) {
    DebugText copy = new DebugText(key, kind, label, lineage);
    copy.pieces.addAll(newPieces);
    return copy;
  }

  @Override
  public String toString() {
    return DebugFrame.flatten(this).text();
  }
}

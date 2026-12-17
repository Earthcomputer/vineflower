package org.jetbrains.java.decompiler.util.debug;

import java.util.*;

/**
 * A flattened {@link DebugText} tree: text split into tokens with their owning node, inlay hints at their positions,
 * and the node hierarchy. This is the per-frame data consumed by the animation.
 *
 * @param text    the flattened text, without inlays (used for equality checks and debugging)
 * @param runs    the tokens of the text
 * @param inlays  the inlay hints
 * @param parents map of node key to the key of its parent (root nodes map to null)
 * @param lineage map of node key to the keys of the nodes it was (transitively) copied from, nearest first
 */
public record DebugFrame(String text, List<Run> runs, List<InlayHint> inlays, Map<String, String> parents, Map<String, List<String>> lineage) {
  /**
   * A token of text.
   *
   * @param occurrence the index of this token among the tokens with the same owner and text, used to match tokens
   *                   between frames
   */
  public record Run(int line, int col, String text, String owner, int occurrence) {
  }

  /**
   * An inlay hint, placed before the character at the given line and column.
   */
  public record InlayHint(int line, int col, InlayKind kind, String text, String owner, int occurrence) {
  }

  public static DebugFrame flatten(DebugText root) {
    Flattener flattener = new Flattener();
    flattener.node(root, null, 0);
    flattener.flushToken();
    return new DebugFrame(flattener.text.toString(), flattener.runs, flattener.inlays, flattener.parents, flattener.lineage);
  }

  /**
   * Whether two frames display exactly the same content (including which node owns which token).
   */
  public boolean sameDisplay(DebugFrame other) {
    return text.equals(other.text) && runs.equals(other.runs) && inlays.equals(other.inlays);
  }

  private static final class Flattener {
    private final StringBuilder text = new StringBuilder();
    private final List<Run> runs = new ArrayList<>();
    private final List<InlayHint> inlays = new ArrayList<>();
    private final Map<String, String> parents = new LinkedHashMap<>();
    private final Map<String, List<String>> lineage = new LinkedHashMap<>();
    private final Map<String, Integer> occurrences = new HashMap<>();

    private int line = 0;
    private int col = 0;
    private boolean atLineStart = true;
    private int lineIndent = 0;

    private final StringBuilder token = new StringBuilder();
    private String tokenOwner = null;
    private int tokenCol = 0;
    private int tokenClass = -1;

    void node(DebugText node, String parent, int indent) {
      parents.put(node.key, parent);
      if (!node.lineage.isEmpty()) {
        lineage.put(node.key, node.lineage);
      }

      for (DebugText.Piece piece : node.pieces) {
        if (piece instanceof DebugText.Literal lit) {
          literal(lit.text(), node.key, indent);
        } else if (piece instanceof DebugText.Newline) {
          newline();
        } else if (piece instanceof DebugText.Inlay inlay) {
          startLine(indent);
          flushToken();
          String occKey = "I\0" + node.key + "\0" + inlay.kind() + "\0" + inlay.text();
          int occ = occurrences.merge(occKey, 1, Integer::sum) - 1;
          inlays.add(new InlayHint(line, col, inlay.kind(), inlay.text(), node.key, occ));
        } else if (piece instanceof DebugText.Child child) {
          node(child.node(), node.key, indent + child.indent());
        } else if (piece instanceof DebugText.ListOf list) {
          int itemIndent = indent + list.indent();
          // Separators and suffixes belong to the item before them, so that they stay with their item when another
          // item is added or removed (instead of shifting from item to item, as tokens are matched by occurrence)
          for (int i = 0; i < list.items().size(); i++) {
            if (i > 0 && !list.separator().isEmpty()) {
              literal(list.separator(), list.items().get(i - 1).key, itemIndent);
            }
            node(list.items().get(i), node.key, itemIndent);
            if (!list.itemSuffix().isEmpty()) {
              literal(list.itemSuffix(), list.items().get(i).key, itemIndent);
            }
            if (list.newlineAfter()) {
              newline();
            }
          }
        }
      }
    }

    private void startLine(int indent) {
      if (atLineStart) {
        atLineStart = false;
        lineIndent = indent;
        col = indent * DebugText.INDENT.length();
        text.append(DebugText.INDENT.repeat(indent));
      }
    }

    private void literal(String str, String owner, int indent) {
      for (int i = 0; i < str.length(); i++) {
        char c = str.charAt(i);
        startLine(indent);
        text.append(c);
        if (c == ' ') {
          flushToken();
          col++;
          continue;
        }

        int cls = charClass(c);
        if (token.length() > 0 && (!owner.equals(tokenOwner) || cls != tokenClass || cls == 2)) {
          flushToken();
        }
        if (token.length() == 0) {
          tokenOwner = owner;
          tokenCol = col;
          tokenClass = cls;
        }
        token.append(c);
        col++;
      }
    }

    private void newline() {
      flushToken();
      text.append('\n');
      line++;
      col = 0;
      atLineStart = true;
    }

    void flushToken() {
      if (token.length() > 0) {
        String str = token.toString();
        String occKey = "T\0" + tokenOwner + "\0" + str;
        int occ = occurrences.merge(occKey, 1, Integer::sum) - 1;
        runs.add(new Run(line, tokenCol, str, tokenOwner, occ));
        token.setLength(0);
        tokenOwner = null;
        tokenClass = -1;
      }
    }

    private static int charClass(char c) {
      if (Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '#' || c == '\'' || c == '"' || c == '\\') {
        return 1; // word
      }
      return 2; // punctuation, each char is its own token
    }
  }
}

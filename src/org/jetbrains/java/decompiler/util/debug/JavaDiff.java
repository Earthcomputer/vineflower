package org.jetbrains.java.decompiler.util.debug;

import java.util.*;

/**
 * Animates the last step of decompilation: writing the final statement tree as Java with {@code toJava}, which adds
 * casts, picks names, registers imports and does other last minute work that is not stored in the tree.
 * <p>
 * The text of the last recorded frame is aligned with the {@code toJava} output, line by line and then token by token
 * within each changed region (a "hunk"). Tokens that are the same in both keep their identity, so they move into place,
 * and the rest of the text is replaced. The result is a sequence of frames: one that removes the inlay hints, then one
 * per hunk, applying the hunks one at a time.
 */
public final class JavaDiff {
  /** The maximum number of hunk steps. Further hunks are merged with their neighbors. */
  public static final int MAX_STEPS = 40;
  // Token alignment within a hunk is quadratic, larger hunks are replaced without matching tokens
  private static final long MAX_LCS_CELLS = 4_000_000;

  private JavaDiff() {
  }

  /**
   * A frame of the animation.
   *
   * @param focus the owners of the tokens that change in the step leading to this frame
   */
  public record Step(DebugFrame frame, Set<String> focus) {
  }

  private record Token(int col, String text) {
  }

  private record OldLine(List<DebugFrame.Run> runs) {
    String signature() {
      StringBuilder sb = new StringBuilder();
      for (DebugFrame.Run run : runs) {
        sb.append(run.text()).append('\0');
      }
      return sb.toString();
    }
  }

  private record NewLine(List<Token> tokens) {
    String signature() {
      StringBuilder sb = new StringBuilder();
      for (Token token : tokens) {
        sb.append(token.text()).append('\0');
      }
      return sb.toString();
    }
  }

  /** A region of lines: either equal lines (one old line per new line), or a hunk of changed lines. */
  private record Segment(List<OldLine> oldLines, List<NewLine> newLines, boolean equal) {
  }

  /**
   * Builds the steps from a frame to the {@code toJava} output.
   *
   * @param java the {@code toJava} output, with lines separated by {@code \n} and indented with {@link DebugText#INDENT}
   */
  public static List<Step> steps(DebugFrame from, String java) {
    List<OldLine> oldLines = oldLines(from);
    List<NewLine> newLines = newLines(java);
    List<Segment> segments = align(oldLines, newLines);

    // Hunks are applied one by one, in chunks if there are too many
    List<Integer> hunks = new ArrayList<>();
    for (int i = 0; i < segments.size(); i++) {
      if (!segments.get(i).equal()) {
        hunks.add(i);
      }
    }
    // Hunks are applied from top to bottom, in reading order
    int perStep = Math.max(1, (hunks.size() + MAX_STEPS - 1) / MAX_STEPS);

    List<Step> steps = new ArrayList<>();
    // First, drop the inlays and lay out equal lines as toJava does
    steps.add(new Step(build(segments, Set.of()), Set.of()));
    Set<Integer> applied = new HashSet<>();
    for (int i = 0; i < hunks.size(); i += perStep) {
      List<Integer> chunk = hunks.subList(i, Math.min(hunks.size(), i + perStep));
      Set<String> focus = new LinkedHashSet<>();
      for (int hunk : chunk) {
        applied.add(hunk);
        for (OldLine line : segments.get(hunk).oldLines()) {
          for (DebugFrame.Run run : line.runs()) {
            focus.add(run.owner());
          }
        }
        focus.add(hunkOwner(hunk));
      }
      steps.add(new Step(build(segments, applied), focus));
    }
    return steps;
  }

  private static String hunkOwner(int segment) {
    return "java/" + segment;
  }

  // *****************************************************************************
  // lines
  // *****************************************************************************

  private static List<OldLine> oldLines(DebugFrame frame) {
    List<List<DebugFrame.Run>> lines = new ArrayList<>();
    for (String ignored : frame.text().split("\n", -1)) {
      lines.add(new ArrayList<>());
    }
    for (DebugFrame.Run run : frame.runs()) {
      while (lines.size() <= run.line()) {
        lines.add(new ArrayList<>());
      }
      lines.get(run.line()).add(run);
    }
    List<OldLine> res = new ArrayList<>();
    for (List<DebugFrame.Run> runs : lines) {
      runs.sort(Comparator.comparingInt(DebugFrame.Run::col));
      res.add(new OldLine(runs));
    }
    // A trailing empty line comes from the final newline
    while (!res.isEmpty() && res.get(res.size() - 1).runs().isEmpty()) {
      res.remove(res.size() - 1);
    }
    return res;
  }

  /**
   * Splits Java text into lines of tokens, the same way {@link DebugFrame} splits debug text.
   */
  static List<NewLine> newLines(String java) {
    List<NewLine> res = new ArrayList<>();
    for (String line : java.split("\n", -1)) {
      List<Token> tokens = new ArrayList<>();
      StringBuilder token = new StringBuilder();
      int start = 0;
      for (int col = 0; col < line.length(); col++) {
        char c = line.charAt(col);
        if (c == ' ' || c == '\t' || c == '\r') {
          flush(tokens, token, start);
          continue;
        }
        boolean word = isWordChar(c);
        if (token.length() > 0 && (!word || !isWordChar(token.charAt(token.length() - 1)))) {
          flush(tokens, token, start);
        }
        if (token.length() == 0) {
          start = col;
        }
        token.append(c);
      }
      flush(tokens, token, start);
      res.add(new NewLine(tokens));
    }
    while (!res.isEmpty() && res.get(res.size() - 1).tokens().isEmpty()) {
      res.remove(res.size() - 1);
    }
    return res;
  }

  private static void flush(List<Token> tokens, StringBuilder token, int start) {
    if (token.length() > 0) {
      tokens.add(new Token(start, token.toString()));
      token.setLength(0);
    }
  }

  // Must match DebugFrame's token classes
  private static boolean isWordChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '#' || c == '\'' || c == '"' || c == '\\';
  }

  /**
   * Converts the indentation of Java text to {@link DebugText#INDENT}, and removes the indentation common to all lines.
   */
  public static String normalizeIndent(String java, String indent) {
    String[] lines = java.replace("\r\n", "\n").split("\n", -1);
    int[] levels = new int[lines.length];
    String[] bodies = new String[lines.length];
    int min = Integer.MAX_VALUE;
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      int level = 0;
      int pos = 0;
      if (!indent.isEmpty()) {
        while (line.startsWith(indent, pos)) {
          level++;
          pos += indent.length();
        }
      }
      levels[i] = level;
      bodies[i] = line.substring(pos);
      if (!bodies[i].isBlank()) {
        min = Math.min(min, level);
      }
    }
    if (min == Integer.MAX_VALUE) {
      min = 0;
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < lines.length; i++) {
      if (i > 0) {
        sb.append('\n');
      }
      if (!bodies[i].isBlank()) {
        sb.append(DebugText.INDENT.repeat(levels[i] - min)).append(bodies[i]);
      }
    }
    return sb.toString();
  }

  // *****************************************************************************
  // alignment
  // *****************************************************************************

  private static List<Segment> align(List<OldLine> oldLines, List<NewLine> newLines) {
    List<String> a = oldLines.stream().map(OldLine::signature).toList();
    List<String> b = newLines.stream().map(NewLine::signature).toList();
    int[][] dp = lcsTable(a, b);

    List<Segment> segments = new ArrayList<>();
    List<OldLine> pendingOld = new ArrayList<>();
    List<NewLine> pendingNew = new ArrayList<>();
    int i = 0;
    int j = 0;
    while (i < a.size() || j < b.size()) {
      if (i < a.size() && j < b.size() && a.get(i).equals(b.get(j))) {
        if (!pendingOld.isEmpty() || !pendingNew.isEmpty()) {
          segments.add(new Segment(pendingOld, pendingNew, false));
          pendingOld = new ArrayList<>();
          pendingNew = new ArrayList<>();
        }
        segments.add(new Segment(List.of(oldLines.get(i)), List.of(newLines.get(j)), true));
        i++;
        j++;
      } else if (j >= b.size() || (i < a.size() && dp[i + 1][j] >= dp[i][j + 1])) {
        pendingOld.add(oldLines.get(i++));
      } else {
        pendingNew.add(newLines.get(j++));
      }
    }
    if (!pendingOld.isEmpty() || !pendingNew.isEmpty()) {
      segments.add(new Segment(pendingOld, pendingNew, false));
    }
    return segments;
  }

  // dp[i][j] = LCS length of a[i..] and b[j..]
  private static int[][] lcsTable(List<String> a, List<String> b) {
    int[][] dp = new int[a.size() + 1][b.size() + 1];
    for (int i = a.size() - 1; i >= 0; i--) {
      for (int j = b.size() - 1; j >= 0; j--) {
        dp[i][j] = a.get(i).equals(b.get(j)) ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
      }
    }
    return dp;
  }

  // *****************************************************************************
  // frames
  // *****************************************************************************

  private static DebugFrame build(List<Segment> segments, Set<Integer> applied) {
    List<DebugFrame.Run> runs = new ArrayList<>();
    StringBuilder text = new StringBuilder();
    int line = 0;
    for (int s = 0; s < segments.size(); s++) {
      Segment segment = segments.get(s);
      if (segment.equal()) {
        // Same tokens: keep their identity, at the place toJava puts them
        List<DebugFrame.Run> old = segment.oldLines().get(0).runs();
        List<Token> tokens = segment.newLines().get(0).tokens();
        for (int k = 0; k < tokens.size(); k++) {
          DebugFrame.Run run = old.get(k);
          runs.add(new DebugFrame.Run(line, tokens.get(k).col(), run.text(), run.owner(), run.occurrence()));
        }
        appendLine(text, line, tokens);
        line++;
      } else if (!applied.contains(s)) {
        for (OldLine oldLine : segment.oldLines()) {
          List<Token> tokens = new ArrayList<>();
          for (DebugFrame.Run run : oldLine.runs()) {
            runs.add(new DebugFrame.Run(line, run.col(), run.text(), run.owner(), run.occurrence()));
            tokens.add(new Token(run.col(), run.text()));
          }
          appendLine(text, line, tokens);
          line++;
        }
      } else {
        line = applyHunk(segment, s, line, runs, text);
      }
    }
    return new DebugFrame(text.toString(), runs, List.of(), Map.of(), Map.of());
  }

  private static int applyHunk(Segment segment, int index, int line, List<DebugFrame.Run> runs, StringBuilder text) {
    List<DebugFrame.Run> old = new ArrayList<>();
    for (OldLine oldLine : segment.oldLines()) {
      old.addAll(oldLine.runs());
    }
    List<int[]> positions = new ArrayList<>(); // (line, token index) of the new tokens
    List<String> newTexts = new ArrayList<>();
    for (int l = 0; l < segment.newLines().size(); l++) {
      List<Token> tokens = segment.newLines().get(l).tokens();
      for (int k = 0; k < tokens.size(); k++) {
        positions.add(new int[]{l, k});
        newTexts.add(tokens.get(k).text());
      }
    }

    // Match tokens with the same text, in order
    DebugFrame.Run[] match = new DebugFrame.Run[newTexts.size()];
    if ((long) old.size() * newTexts.size() <= MAX_LCS_CELLS) {
      List<String> oldTexts = old.stream().map(DebugFrame.Run::text).toList();
      int[][] dp = lcsTable(oldTexts, newTexts);
      int i = 0;
      int j = 0;
      while (i < oldTexts.size() && j < newTexts.size()) {
        if (oldTexts.get(i).equals(newTexts.get(j))) {
          match[j] = old.get(i);
          i++;
          j++;
        } else if (dp[i + 1][j] >= dp[i][j + 1]) {
          i++;
        } else {
          j++;
        }
      }
    }

    String owner = hunkOwner(index);
    Map<String, Integer> occurrences = new HashMap<>();
    for (int t = 0; t < newTexts.size(); t++) {
      int[] pos = positions.get(t);
      Token token = segment.newLines().get(pos[0]).tokens().get(pos[1]);
      DebugFrame.Run source = match[t];
      if (source != null) {
        runs.add(new DebugFrame.Run(line + pos[0], token.col(), token.text(), source.owner(), source.occurrence()));
      } else {
        int occ = occurrences.merge(token.text(), 1, Integer::sum) - 1;
        runs.add(new DebugFrame.Run(line + pos[0], token.col(), token.text(), owner, occ));
      }
    }
    for (NewLine newLine : segment.newLines()) {
      appendLine(text, line++, newLine.tokens());
    }
    return line;
  }

  private static void appendLine(StringBuilder text, int line, List<Token> tokens) {
    if (line > 0) {
      text.append('\n');
    }
    int col = 0;
    for (Token token : tokens) {
      while (col < token.col()) {
        text.append(' ');
        col++;
      }
      text.append(token.text());
      col += token.text().length();
    }
  }
}

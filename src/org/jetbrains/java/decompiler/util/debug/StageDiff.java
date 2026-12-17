package org.jetbrains.java.decompiler.util.debug;

import java.util.*;

/**
 * Computes the difference between two snapshots of a debug text tree, split into independent change groups.
 * <p>
 * Nodes are matched by key (derived from statement/exprent ids). Each node in either tree is classified as unchanged,
 * modified (its own content changed), moved (its parent or slot changed), added or removed. Changed nodes are grouped
 * with union-find, so that unrelated transformations end up in separate groups:
 * <ul>
 *   <li>A node added to, removed from or moved in/out of a <em>single</em> child slot is grouped with that parent,
 *   since the parent's own content changes with it.</li>
 *   <li>A node added to or removed from a <em>list</em> is not grouped with the parent; the list is merged when
 *   building intermediate frames, so each item can change independently.</li>
 *   <li>Subtrees that are added or removed as a whole form one group.</li>
 * </ul>
 * The groups are ordered by {@link GroupOrder}, and intermediate frames are built by applying the groups one by one.
 */
public final class StageDiff {
  /** The maximum number of steps a single stage is split into. Further groups are merged together. */
  public static final int MAX_STEPS = 40;

  public enum GroupOrder {
    /** Inner (deeper) changes are applied before outer ones, and siblings in order. Post-order. */
    INSIDE_OUT,
    /** Outer changes are applied before inner ones, and siblings in order. Pre-order. */
    OUTSIDE_IN
  }

  /**
   * A step of the animation: the frame after applying one change group.
   *
   * @param focus the keys of the nodes that changed in this step
   */
  public record Step(DebugText frame, Set<String> focus) {
  }

  private final TreeIndex before;
  private final TreeIndex after;

  private final Set<String> added = new HashSet<>();
  private final Set<String> removed = new HashSet<>();
  private final Set<String> modified = new HashSet<>();
  private final Set<String> moved = new HashSet<>();

  private final Map<String, Integer> groupOf = new HashMap<>();
  private final List<Set<String>> groups = new ArrayList<>();

  public StageDiff(DebugText before, DebugText after) {
    this.before = new TreeIndex(before);
    this.after = new TreeIndex(after);
    classify();
    group();
  }

  public boolean hasChanges() {
    return !groups.isEmpty();
  }

  public int groupCount() {
    return groups.size();
  }

  public Set<String> added() {
    return Collections.unmodifiableSet(added);
  }

  public Set<String> removed() {
    return Collections.unmodifiableSet(removed);
  }

  public Set<String> modified() {
    return Collections.unmodifiableSet(modified);
  }

  public Set<String> moved() {
    return Collections.unmodifiableSet(moved);
  }

  /**
   * @return the change groups, unordered
   */
  public List<Set<String>> groups() {
    return Collections.unmodifiableList(groups);
  }

  // *****************************************************************************
  // classification
  // *****************************************************************************

  private void classify() {
    for (String key : after.nodes.keySet()) {
      if (!before.nodes.containsKey(key)) {
        added.add(key);
      }
    }
    for (String key : before.nodes.keySet()) {
      if (!after.nodes.containsKey(key)) {
        removed.add(key);
      }
    }

    for (String key : after.nodes.keySet()) {
      if (!before.nodes.containsKey(key)) {
        continue;
      }

      if (!before.nodes.get(key).ownSignature().equals(after.nodes.get(key).ownSignature())) {
        modified.add(key);
      }

      if (!Objects.equals(before.parent.get(key), after.parent.get(key)) || !Objects.equals(before.slot.get(key), after.slot.get(key))) {
        moved.add(key);
      }
    }

    // Reordering within the same list
    for (String key : after.nodes.keySet()) {
      DebugText a = after.nodes.get(key);
      DebugText b = before.nodes.get(key);
      if (b == null) {
        continue;
      }
      List<List<String>> aLists = listKeys(a);
      List<List<String>> bLists = listKeys(b);
      for (int i = 0; i < Math.min(aLists.size(), bLists.size()); i++) {
        List<String> bItems = bLists.get(i);
        List<String> aItems = aLists.get(i);
        if (bItems.equals(aItems)) {
          continue;
        }
        Set<String> common = new HashSet<>(lcs(bItems, aItems));
        for (String item : aItems) {
          if (!common.contains(item) && bItems.contains(item)) {
            moved.add(item);
          }
        }
      }
    }
  }

  private static List<List<String>> listKeys(DebugText node) {
    List<List<String>> res = new ArrayList<>();
    for (DebugText.Piece piece : node.pieces) {
      if (piece instanceof DebugText.ListOf list) {
        List<String> keys = new ArrayList<>();
        for (DebugText item : list.items()) {
          keys.add(item.key);
        }
        res.add(keys);
      }
    }
    return res;
  }

  private boolean isChanged(String key) {
    return added.contains(key) || removed.contains(key) || modified.contains(key) || moved.contains(key);
  }

  // *****************************************************************************
  // grouping
  // *****************************************************************************

  private void group() {
    Map<String, String> uf = new HashMap<>();
    Set<String> changed = new LinkedHashSet<>();
    for (String key : after.order) {
      if (isChanged(key)) {
        changed.add(key);
      }
    }
    for (String key : before.order) {
      if (isChanged(key)) {
        changed.add(key);
      }
    }
    for (String key : changed) {
      uf.put(key, key);
    }

    for (String key : changed) {
      String pa = after.parent.get(key);
      if (after.nodes.containsKey(key) && pa != null) {
        Slot slot = after.slot.get(key);
        if (!slot.list() && (added.contains(key) || moved.contains(key))) {
          union(uf, key, pa);
        }
        if (added.contains(key) && added.contains(pa)) {
          union(uf, key, pa);
        }
      }

      // A node moved into a new node (or out of a removed one) is one change with it, even in a list. Otherwise the
      // node would leave its old place in one step and only appear in its new place with its new parent.
      if (moved.contains(key)) {
        if (pa != null && added.contains(pa)) {
          union(uf, key, pa);
        }
        String oldParent = before.parent.get(key);
        if (oldParent != null && removed.contains(oldParent)) {
          union(uf, key, oldParent);
        }
      }

      // A copy is one change with its source (e.g. an inlined value and the assignment it came from)
      if (added.contains(key)) {
        for (String source : after.nodes.get(key).lineage) {
          if (changed.contains(source)) {
            union(uf, key, source);
            break;
          }
        }
      }

      String pb = before.parent.get(key);
      if (before.nodes.containsKey(key) && pb != null) {
        Slot slot = before.slot.get(key);
        if (!slot.list() && (removed.contains(key) || moved.contains(key))) {
          union(uf, key, pb);
        }
        if (removed.contains(key) && removed.contains(pb)) {
          union(uf, key, pb);
        }
      }
    }

    Map<String, Integer> rootToGroup = new HashMap<>();
    for (String key : uf.keySet().stream().sorted(Comparator.comparingInt(this::stableIndex)).toList()) {
      String root = find(uf, key);
      Integer group = rootToGroup.get(root);
      if (group == null) {
        group = groups.size();
        rootToGroup.put(root, group);
        groups.add(new LinkedHashSet<>());
      }
      groups.get(group).add(key);
      groupOf.put(key, group);
    }
  }

  private int stableIndex(String key) {
    Integer idx = after.preIndex.get(key);
    if (idx != null) {
      return idx;
    }
    return after.order.size() + before.preIndex.getOrDefault(key, 0);
  }

  private static void union(Map<String, String> uf, String a, String b) {
    uf.putIfAbsent(a, a);
    uf.putIfAbsent(b, b);
    String ra = find(uf, a);
    String rb = find(uf, b);
    if (!ra.equals(rb)) {
      uf.put(ra, rb);
    }
  }

  private static String find(Map<String, String> uf, String key) {
    String cur = key;
    while (!uf.get(cur).equals(cur)) {
      String next = uf.get(cur);
      uf.put(cur, uf.get(next));
      cur = next;
    }
    return cur;
  }

  // *****************************************************************************
  // ordering
  // *****************************************************************************

  /**
   * Orders the groups in the given order.
   *
   * @return group indices
   */
  public List<Integer> orderedGroups(GroupOrder order) {
    List<Integer> res = new ArrayList<>();
    for (int i = 0; i < groups.size(); i++) {
      res.add(i);
    }

    Map<Integer, int[]> sortKeys = new HashMap<>();
    for (int i = 0; i < groups.size(); i++) {
      sortKeys.put(i, sortKey(groups.get(i), order));
    }
    res.sort((x, y) -> Arrays.compare(sortKeys.get(x), sortKeys.get(y)));
    return res;
  }

  private int[] sortKey(Set<String> group, GroupOrder order) {
    // The anchor is the shallowest node of the group
    String anchor = null;
    int anchorDepth = Integer.MAX_VALUE;
    for (String key : group) {
      int depth = after.nodes.containsKey(key) ? after.depth.get(key) : before.depth.get(key);
      if (depth < anchorDepth) {
        anchorDepth = depth;
        anchor = key;
      }
    }

    // Find the nearest ancestor-or-self that exists in the after tree, as a common reference
    String ref = anchor;
    while (ref != null && !after.nodes.containsKey(ref)) {
      ref = before.parent.get(ref);
    }

    int primary;
    if (ref == null) {
      primary = 0;
    } else {
      primary = order == GroupOrder.INSIDE_OUT ? after.postIndex.get(ref) : after.preIndex.get(ref);
    }

    int secondary = order == GroupOrder.INSIDE_OUT ? -anchorDepth : anchorDepth;
    int tertiary = before.preIndex.getOrDefault(anchor, after.preIndex.getOrDefault(anchor, 0));
    return new int[]{primary, secondary, tertiary};
  }

  // *****************************************************************************
  // frames
  // *****************************************************************************

  /**
   * Builds the animation steps of this stage, applying the groups one by one in the given order. Steps that do not
   * change the displayed text are merged into the next step. If intermediate frames can't be built consistently, a
   * single step from the before to the after tree is returned.
   */
  public List<Step> steps(GroupOrder order) {
    if (groups.isEmpty()) {
      return List.of();
    }

    // Intermediate frames must be consistent: every node that is in both trees is shown in every frame, and every
    // other node exactly while its group is (or isn't) applied. Otherwise a node could disappear in one step and
    // reappear in a later one. When a frame isn't consistent, the groups involved are merged and the steps rebuilt.
    for (int attempt = 0; attempt < 64; attempt++) {
      List<Step> steps;
      try {
        steps = tryBuildSteps(order);
      } catch (Inconsistent e) {
        if (mergeGroups(e.groups)) {
          continue;
        }
        break;
      } catch (RuntimeException e) {
        break;
      }
      // The fully applied frame must display the same as the after tree
      DebugFrame expected = DebugFrame.flatten(after.root);
      if (!steps.isEmpty() && DebugFrame.flatten(steps.get(steps.size() - 1).frame()).sameDisplay(expected)) {
        return steps;
      }
      break;
    }

    Set<String> all = new LinkedHashSet<>();
    groups.forEach(all::addAll);
    return List.of(new Step(after.root, all));
  }

  /** Thrown when an intermediate frame is inconsistent, with the groups that must be merged to fix it. */
  private static final class Inconsistent extends RuntimeException {
    final Set<Integer> groups;

    Inconsistent(Set<Integer> groups) {
      super(null, null, false, false);
      this.groups = groups;
    }
  }

  private List<Step> tryBuildSteps(GroupOrder order) {
    List<Integer> ordered = orderedGroups(order);
    List<List<Integer>> chunks = chunk(ordered);

    List<Step> steps = new ArrayList<>();
    Set<Integer> applied = new HashSet<>();
    DebugFrame previous = DebugFrame.flatten(before.root);
    Set<String> pendingFocus = new LinkedHashSet<>();
    for (List<Integer> chunk : chunks) {
      applied.addAll(chunk);
      for (int group : chunk) {
        pendingFocus.addAll(groups.get(group));
      }

      Set<String> violations = new LinkedHashSet<>();
      DebugText frame = build(applied, violations);
      checkPresence(frame, applied, violations);
      if (!violations.isEmpty()) {
        Set<Integer> merge = new HashSet<>(chunk);
        for (String key : violations) {
          merge.addAll(groupsAround(key));
        }
        throw new Inconsistent(merge);
      }

      DebugFrame flat = DebugFrame.flatten(frame);
      if (!visiblyDifferent(previous, flat) && applied.size() < groups.size()) {
        continue;
      }
      steps.add(new Step(frame, pendingFocus));
      pendingFocus = new LinkedHashSet<>();
      previous = flat;
    }
    return steps;
  }

  /** Adds the nodes whose presence in a frame doesn't match the applied groups to `violations`. */
  private void checkPresence(DebugText frame, Set<Integer> applied, Set<String> violations) {
    Set<String> present = new HashSet<>();
    collectKeys(frame, present);
    Set<String> all = new HashSet<>(before.nodes.keySet());
    all.addAll(after.nodes.keySet());
    for (String key : all) {
      boolean inA = after.nodes.containsKey(key);
      boolean inB = before.nodes.containsKey(key);
      boolean expected = inA && inB || (inA ? isApplied(key, applied) : !isApplied(key, applied));
      if (expected != present.contains(key)) {
        violations.add(key);
      }
    }
  }

  private static void collectKeys(DebugText node, Set<String> out) {
    out.add(node.key);
    for (DebugText child : node.children()) {
      collectKeys(child, out);
    }
  }

  /** The groups of a node and of its nearest changed ancestors in both trees. */
  private Set<Integer> groupsAround(String key) {
    Set<Integer> res = new HashSet<>();
    for (TreeIndex tree : List.of(before, after)) {
      String cur = key;
      boolean first = true;
      while (cur != null) {
        Integer group = groupOf.get(cur);
        if (group != null) {
          res.add(group);
          if (!first) {
            break;
          }
        }
        first = false;
        cur = tree.parent.get(cur);
      }
    }
    return res;
  }

  /**
   * Merges the given groups into one.
   *
   * @return whether anything changed
   */
  private boolean mergeGroups(Set<Integer> merge) {
    if (merge.size() < 2) {
      return false;
    }
    List<Set<String>> old = new ArrayList<>(groups);
    groups.clear();
    groupOf.clear();
    Set<String> merged = new LinkedHashSet<>();
    int mergedIndex = -1;
    for (int i = 0; i < old.size(); i++) {
      if (merge.contains(i)) {
        if (mergedIndex < 0) {
          mergedIndex = groups.size();
          groups.add(merged);
        }
        merged.addAll(old.get(i));
      } else {
        groups.add(old.get(i));
      }
    }
    for (int i = 0; i < groups.size(); i++) {
      for (String key : groups.get(i)) {
        groupOf.put(key, i);
      }
    }
    return true;
  }

  private static List<List<Integer>> chunk(List<Integer> ordered) {
    List<List<Integer>> chunks = new ArrayList<>();
    int perChunk = (ordered.size() + MAX_STEPS - 1) / MAX_STEPS;
    for (int i = 0; i < ordered.size(); i += perChunk) {
      chunks.add(ordered.subList(i, Math.min(ordered.size(), i + perChunk)));
    }
    return chunks;
  }

  /**
   * Whether the visible content (text and inlays, ignoring which node owns them) differs.
   */
  public static boolean visiblyDifferent(DebugFrame a, DebugFrame b) {
    if (!a.text().equals(b.text())) {
      return true;
    }
    if (a.inlays().size() != b.inlays().size()) {
      return true;
    }
    for (int i = 0; i < a.inlays().size(); i++) {
      DebugFrame.InlayHint x = a.inlays().get(i);
      DebugFrame.InlayHint y = b.inlays().get(i);
      if (x.line() != y.line() || x.col() != y.col() || x.kind() != y.kind() || !x.text().equals(y.text())) {
        return true;
      }
    }
    return false;
  }

  private boolean isApplied(String key, Set<Integer> applied) {
    Integer group = groupOf.get(key);
    return group == null || applied.contains(group);
  }

  DebugText build(Set<Integer> applied) {
    Set<String> violations = new LinkedHashSet<>();
    DebugText res = build(applied, violations);
    if (!violations.isEmpty()) {
      throw new IllegalStateException("Duplicate keys in frame: " + violations);
    }
    return res;
  }

  private DebugText build(Set<Integer> applied, Set<String> violations) {
    Set<String> seen = new HashSet<>();
    String rootKey = after.root.key;
    if (!rootKey.equals(before.root.key)) {
      // The root itself was replaced
      boolean appliedRoot = isApplied(rootKey, applied);
      return build(appliedRoot ? rootKey : before.root.key, applied, seen, violations);
    }
    return build(rootKey, applied, seen, violations);
  }

  private DebugText build(String key, Set<Integer> applied, Set<String> seen, Set<String> violations) {
    if (!seen.add(key)) {
      violations.add(key);
    }

    boolean inA = after.nodes.containsKey(key);
    boolean inB = before.nodes.containsKey(key);
    boolean chooseA;
    if (inA && inB) {
      chooseA = !modified.contains(key) || isApplied(key, applied);
    } else {
      chooseA = inA;
    }

    DebugText src = chooseA ? after.nodes.get(key) : before.nodes.get(key);
    DebugText other = chooseA ? (inB ? before.nodes.get(key) : null) : (inA ? after.nodes.get(key) : null);
    List<DebugText.ListOf> otherLists = new ArrayList<>();
    if (other != null) {
      for (DebugText.Piece piece : other.pieces) {
        if (piece instanceof DebugText.ListOf list) {
          otherLists.add(list);
        }
      }
    }

    List<DebugText.Piece> pieces = new ArrayList<>();
    int listIndex = 0;
    for (DebugText.Piece piece : src.pieces) {
      if (piece instanceof DebugText.Child child) {
        pieces.add(new DebugText.Child(build(child.node().key, applied, seen, violations), child.indent()));
      } else if (piece instanceof DebugText.ListOf list) {
        DebugText.ListOf otherList = listIndex < otherLists.size() ? otherLists.get(listIndex) : null;
        listIndex++;

        List<String> srcKeys = list.items().stream().map(DebugText::getKey).toList();
        List<String> otherKeys = otherList == null ? List.of() : otherList.items().stream().map(DebugText::getKey).toList();
        List<String> bKeys = chooseA ? otherKeys : srcKeys;
        List<String> aKeys = chooseA ? srcKeys : otherKeys;

        List<DebugText> items = new ArrayList<>();
        for (Merged merged : merge(bKeys, aKeys)) {
          boolean include = switch (merged.side()) {
            case BOTH -> true;
            case BEFORE -> !isApplied(merged.key(), applied);
            case AFTER -> isApplied(merged.key(), applied);
          };
          if (include && !seen.contains(merged.key())) {
            items.add(build(merged.key(), applied, seen, violations));
          } else if (include) {
            violations.add(merged.key());
          }
        }
        pieces.add(new DebugText.ListOf(items, list.separator(), list.itemSuffix(), list.newlineAfter(), list.indent()));
      } else {
        pieces.add(piece);
      }
    }

    return src.withPieces(pieces);
  }

  private enum Side {BEFORE, AFTER, BOTH}

  private record Merged(String key, Side side) {
  }

  /**
   * Merges two lists of keys, keeping their longest common subsequence as shared elements.
   */
  private static List<Merged> merge(List<String> b, List<String> a) {
    int[][] dp = lcsTable(b, a);
    List<Merged> res = new ArrayList<>();
    int i = 0;
    int j = 0;
    while (i < b.size() && j < a.size()) {
      if (b.get(i).equals(a.get(j))) {
        res.add(new Merged(b.get(i), Side.BOTH));
        i++;
        j++;
      } else if (dp[i + 1][j] >= dp[i][j + 1]) {
        res.add(new Merged(b.get(i), Side.BEFORE));
        i++;
      } else {
        res.add(new Merged(a.get(j), Side.AFTER));
        j++;
      }
    }
    while (i < b.size()) {
      res.add(new Merged(b.get(i++), Side.BEFORE));
    }
    while (j < a.size()) {
      res.add(new Merged(a.get(j++), Side.AFTER));
    }
    return res;
  }

  private static List<String> lcs(List<String> b, List<String> a) {
    List<String> res = new ArrayList<>();
    for (Merged merged : merge(b, a)) {
      if (merged.side() == Side.BOTH) {
        res.add(merged.key());
      }
    }
    return res;
  }

  // dp[i][j] = LCS length of b[i..] and a[j..]
  private static int[][] lcsTable(List<String> b, List<String> a) {
    int[][] dp = new int[b.size() + 1][a.size() + 1];
    for (int i = b.size() - 1; i >= 0; i--) {
      for (int j = a.size() - 1; j >= 0; j--) {
        dp[i][j] = b.get(i).equals(a.get(j)) ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
      }
    }
    return dp;
  }

  // *****************************************************************************
  // tree index
  // *****************************************************************************

  /**
   * The slot of a node in its parent.
   *
   * @param list    whether the slot is a list
   * @param ordinal the index of the slot among the parent's child and list pieces
   */
  record Slot(boolean list, int ordinal) {
  }

  private static final class TreeIndex {
    final DebugText root;
    final Map<String, DebugText> nodes = new HashMap<>();
    final Map<String, String> parent = new HashMap<>();
    final Map<String, Slot> slot = new HashMap<>();
    final Map<String, Integer> depth = new HashMap<>();
    final Map<String, Integer> preIndex = new HashMap<>();
    final Map<String, Integer> postIndex = new HashMap<>();
    final List<String> order = new ArrayList<>();

    TreeIndex(DebugText root) {
      this.root = root;
      visit(root, null, null, 0);
    }

    private void visit(DebugText node, String parentKey, Slot nodeSlot, int d) {
      if (nodes.containsKey(node.key)) {
        throw new IllegalStateException("Duplicate key " + node.key + ", keys must be made unique first");
      }
      nodes.put(node.key, node);
      parent.put(node.key, parentKey);
      slot.put(node.key, nodeSlot);
      depth.put(node.key, d);
      preIndex.put(node.key, order.size());
      order.add(node.key);

      int ordinal = 0;
      for (DebugText.Piece piece : node.pieces) {
        if (piece instanceof DebugText.Child child) {
          visit(child.node(), node.key, new Slot(false, ordinal), d + 1);
          ordinal++;
        } else if (piece instanceof DebugText.ListOf list) {
          for (DebugText item : list.items()) {
            visit(item, node.key, new Slot(true, ordinal), d + 1);
          }
          ordinal++;
        }
      }

      postIndex.put(node.key, postIndex.size());
    }
  }
}

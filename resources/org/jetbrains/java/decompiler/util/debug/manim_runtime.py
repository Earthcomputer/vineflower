# ---------------------------------------------------------------------------------------------------------------------
# Vineflower decompilation animation runtime (manim community edition).
#
# The animation data (DATA, below) contains, per scene:
#   lines:   a table of lines, each [[[col, text, owner, occurrence]], [[col, kind, text, owner, occurrence]]]
#            (tokens, then inlay hints)
#   frames:  a list of frames, each a list of indices into the line table
#   lineage: {owner: [owners it was copied from, nearest first]}
#   memory:  {frame: {"title", "lines": [line indices]}}: what a stage holds outside of the code at that frame (such as
#            the expression stack), shown in a panel next to the code. Tokens move between the code and the panel.
#   events:  [{"type": "init" | "stage" | "phase", "name", "detail", "phase", "changed", "description"?, "intro"?,
#              "steps": [{"from": frame, "to": frame, "style", "focus": [owners], "label"?, "fast"?, "wide"?, "mark"?,
#              "pace"?}]}]
#            description: what the stage does, shown below its title. intro: the first time a stage with this description
#            changes the code, which pauses for it to be read. pace: how long the step takes relative to normal. A "mark"
#            step points out the focused nodes of the current frame (highlighted by kind) before the next steps.
#            A phase event that changes the display shows the phase as its title.
#
# Tokens are matched between frames by (owner, text, occurrence), where the owner is the key of the decompiler node
# (statement/exprent) that produced the token. Matched tokens move, copied nodes animate out of their source, tokens
# of the same node that changed morph into each other, and everything else fades.
#
# The changed region of a step (the lines that differ between its frames) is scrolled into view, horizontally too. A
# step whose changed region doesn't fit on screen is played on compacted frames, where runs of unchanged lines are
# temporarily replaced by FOLD_TEXT, and zoomed out if that is not enough.
# ---------------------------------------------------------------------------------------------------------------------

import json
import math
import os
import time

from manim import *

# Scenes contain thousands of glyph mobjects. Hashing them for the partial movie cache is slow, and the cache never hits.
config.disable_caching = True
config.disable_caching_warning = True

# Appearance
# The first installed font of this list is used. It must be monospaced.
FONT_CANDIDATES = ["JetBrains Mono", "DejaVu Sans Mono", "Source Code Pro", "Fira Mono", "Liberation Mono",
                   "Noto Sans Mono", "Consolas", "Menlo", "Courier New"]


def _pick_font():
    try:
        import manimpango

        fonts = set(manimpango.list_fonts())
        for font in FONT_CANDIDATES:
            if font in fonts:
                return font
    except Exception:
        pass
    return "Monospace"


FONT = _pick_font()
BACKGROUND_COLOR = "#1e1f22"
TEXT_COLOR = "#bcbec4"
TITLE_COLOR = WHITE
DETAIL_COLOR = GREY_B
DESCRIPTION_COLOR = "#8fb5e8"
MARK_COLORS = {"end": "#e0957b", "start": "#2aacb8", "cause": "#f2a03d"}  # kinds of marked nodes
FOCUS_COLOR = YELLOW
FOLD_COLOR = "#6f737a"
FOLD_CONTEXT = 2  # unchanged lines kept on each side of a change when folding
FOLD_HEADERS = 3  # the number of enclosing block headers kept above a change when folding
FOLD_TEXT = "// ..."  # replaces runs of unchanged lines (Java tokens never contain spaces, so this can't clash)
INLAY_COLORS = {
    "ID": "#8c8c8c",
    "SSA": "#c77dbb",
    "TYPE": "#2aacb8",
    "FLOW": "#e0957b",
    "FLAG": "#d5b778",
    "META": "#6fa8f5",
}
INLAY_SCALE = 0.72  # inlay font size, relative to the code font size
INLAY_PADDING = 1  # extra cells around the inlay text

FIT_PERCENTILE = 0.98  # the share of lines that must fit the width of the screen
MAX_CODE_FONT_SIZE = 13
MIN_FIT_CELLS = 90  # the font is never larger than needed to fit this many columns (and leave room for the panel)
MIN_CODE_FONT_SIZE = 7
TITLE_FONT_SIZE = 34
DETAIL_FONT_SIZE = 18
DESCRIPTION_FONT_SIZE = 17

# Timing (seconds)
TITLE_SWAP_TIME = 0.2  # the whole title transition
TITLE_SHIFT = 1.5  # how far titles move during the transition
FLICK_HOLD = 0.05  # how long a stage that didn't change anything stays on screen after its title appears
PAUSE_BEFORE = 0.6  # pause before the animation of a stage that changed the code
PAUSE_AFTER = 0.8  # pause after the animation of a stage that changed the code
STEP_TIME = 1.0  # the duration of a single transformation
HIGHLIGHT_TIME = 0.25  # highlight of the changed region before a transformation
INLAY_STEP_TIME = 0.6  # transformations that only change inlay hints
PHASE_TIME = 0.4  # display change at a phase boundary
INTRO_TIME = 1.6  # extra pause to read the description, the first time a stage with that description changes the code
MARK_TIME = 0.7  # pointing out nodes before a stage
MARK_HOLD = 0.5
CAUSE_TIME = 0.45  # pointing out what a transformation is based on, right before it
CAUSE_HOLD = 0.7
# A pause after each transformation before expressions exist (statement building, the control flow graph), so that
# what was made can be seen before the next one starts
RESULT_HOLD = 0.6
RESULT_HOLD_PHASES = {"Control flow graph", "Structuring"}
SCROLL_TIME = 0.35
FAST_STEP_TIME = 0.5  # substeps: small transformations within a stage (e.g. a single stack variable being inlined)
FAST_HIGHLIGHT_TIME = 0.12
FOLD_TIME = 0.45  # compacting or expanding unchanged lines around a tall change
ZOOM_TIME = 0.45
MIN_ZOOM = 0.3
MIN_ZOOM_FONT_SIZE = 4  # zooming out never makes code smaller than this
WIDE_MIN_ZOOM = 0.7  # steps that change the whole method are zoomed out less, they would be unreadable
INSTRUCTION_STEP_TIME = 0.35  # an instruction turning into an expression (substeps of expression building)

# The memory panel, on the right of the code
# Before expressions exist, edges (shown as inlays such as "→B4" or "exc→#9") are also drawn as arrows in a gutter left
# of the code: left from the line of the edge, up or down, then right into the line of its target. Arrows that would
# overlap are put in separate columns.
ARROW_PHASES = {"Control flow graph", "Structuring"}
ARROW_COLUMN = 1.0  # the distance between two columns of arrows, in cells
ARROW_GAP = 1.2  # the least distance between an arrow and the text of the lines it passes, in cells
MAX_ARROW_COLUMNS = 16  # in the gutter
ARROW_WIDTH = 1.6
ARROW_COLORS = {"regular": "#e0957b", "exception": "#d0656f"}
ARROW_OPACITY = 0.8

PANEL_BASE = 1_000_000  # line numbers of panel rows start here
PANEL_WIDTH = 4.8
PANEL_MAX_FONT_SIZE = 16
PANEL_COLOR = "#2b2d30"
PANEL_BORDER = "#4e5157"

MARGIN_X = 0.4
CODE_TOP = 1.5  # distance between the top of the frame and the top of the code (below the title lines)
CULL_MARGIN = 2  # lines built above and below the visible area
HSCROLL_MARGIN = 4  # cells kept free right of a change that is scrolled into view horizontally

# Read by both the Cairo and the OpenGL renderer
config.background_color = BACKGROUND_COLOR


def _glyph_class():
    """The plain vector mobject class of the active renderer (OpenGL groups only accept OpenGL mobjects)."""
    if config.renderer == RendererType.OPENGL:
        from manim.mobject.opengl.opengl_vectorized_mobject import OpenGLVMobject

        return OpenGLVMobject
    return VMobject


def _z(mobject, z_index):
    """Sets the z index for the Cairo renderer. OpenGL mobjects don't have one; the scene keeps overlays in front."""
    if hasattr(mobject, "set_z_index"):
        mobject.set_z_index(z_index)


def _follow_path(start, end, arc):
    """A path function that moves points rigidly along the path of a token from start to end (centers): an inlay
    following its token keeps its place next to it, instead of taking an arc of its own."""
    along = path_along_arc(arc)

    def path(start_points, end_points, alpha):
        a, b = start, end
        if len(start_points) and len(end_points):
            # TransformFromCopy interpolates backwards, from the target to the source
            forward = np.linalg.norm(start_points.mean(0) - a) + np.linalg.norm(end_points.mean(0) - b)
            backward = np.linalg.norm(start_points.mean(0) - b) + np.linalg.norm(end_points.mean(0) - a)
            if backward < forward:
                a, b = b, a
        center = along(np.array([a]), np.array([b]), alpha)[0]
        return center + (start_points - a) * (1 - alpha) + (end_points - b) * alpha
    return path


def _layout_arrows(edges, first_cols):
    """Lays out the arrows of edges [(source line, target line)] of a frame, given the first visual column of each
    line (None for empty lines).

    The vertical part of an arrow is in a column (a cell, counted from the left of the code, negative in the gutter),
    left of the text of all the lines it spans, as far right as possible: arrows within indented code stay in its
    indentation. Arrows that would overlap are in different columns. The ends of arrows on a line are spread evenly
    over its height: ends of arrows going up above those going down, ordered so that their horizontal parts don't cross
    the vertical parts of the others.

    Returns [(column, source end, target end)], an end being (fraction of the line height from its top, number of
    ends on the line)."""
    n = len(edges)
    if n == 0:
        return []
    bounds, intervals = [], []
    for s, t in edges:
        lo, hi = min(s, t), max(s, t)
        cols = [first_cols[p] for p in range(lo, hi + 1) if first_cols[p] is not None]
        bounds.append(math.floor(((min(cols) if cols else 0) - ARROW_GAP) / ARROW_COLUMN))
        # The ends of arrows going up are above those going down on every line, so the arrows into a line from above
        # and out of it downwards never overlap: only the halves of the end lines are taken
        intervals.append((s + 0.4, s + 0.6) if s == t else (lo + 0.5, hi + 0.5))

    order = sorted(range(n), key=lambda i: intervals[i])
    neighbours = [[] for _ in range(n)]
    for a in range(n):
        i = order[a]
        for b in range(a + 1, n):
            j = order[b]
            if intervals[j][0] >= intervals[i][1] - 1e-9:
                break
            if min(intervals[i][1], intervals[j][1]) - intervals[j][0] > 1e-9:
                neighbours[i].append(j)
                neighbours[j].append(i)

    def assign(sequence):
        columns = [None] * n
        for i in sequence:
            used = {columns[j] for j in neighbours[i] if columns[j] is not None}
            column = bounds[i]
            while column in used:
                column -= 1
            columns[i] = column
        return columns

    # A few greedy orders, keeping the layout that needs the narrowest gutter, then the one furthest right
    length = lambda i: intervals[i][1] - intervals[i][0]
    candidates = [assign(sorted(range(n), key=key)) for key in (
        lambda i: (length(i), intervals[i]),
        lambda i: intervals[i],
        lambda i: (bounds[i], length(i)),
        lambda i: (-bounds[i], length(i)),
    )]
    columns = max(candidates, key=lambda c: (min(c), sum(c)))

    ends = {}
    for i, (s, t) in enumerate(edges):
        if s == t:
            ends.setdefault(s, []).extend([((1, 0), i, 1), ((1, 1), i, 0)])
            continue
        for line, other, role in ((s, t, 0), (t, s, 1)):
            if other < line:
                ends.setdefault(line, []).append(((0, -columns[i]), i, role))  # up: inner arrows on top
            else:
                ends.setdefault(line, []).append(((2, columns[i]), i, role))  # down: outer arrows on top
    placed = [[None, None] for _ in range(n)]
    for line, items in ends.items():
        items.sort()
        for j, (_, i, role) in enumerate(items):
            placed[i][role] = ((j + 1) / (len(items) + 1), len(items))
    return [(columns[i], placed[i][0], placed[i][1]) for i in range(n)]


def _inlay_cells(text):
    return int(math.ceil(len(text) * INLAY_SCALE)) + INLAY_PADDING


def _layout_line(entry):
    """Computes the visual layout of a line [tokens, inlays]: the visual column of every token and inlay, accounting
    for the space taken by inlays (which are inserted before the character at their column, in order). Returns
    ([(vcol, text, owner, occ)], [(vcol, kind, text, owner, occ)], cells)."""
    raw_runs, raw_inlays = entry
    inlays, shifts = [], []  # shifts: (col, cumulative cells of inlays at or before col)
    cumulative, cells = 0, 1
    for col, kind, text, owner, occ in sorted(raw_inlays, key=lambda i: i[0]):  # stable for inlays at the same column
        vcol = col + cumulative
        inlays.append((vcol, kind, text, owner, occ))
        cumulative += _inlay_cells(text)
        shifts.append((col, cumulative))
        cells = max(cells, vcol + _inlay_cells(text))
    runs = []
    for col, text, owner, occ in raw_runs:
        shift = 0
        for inlay_col, total in shifts:
            if inlay_col <= col:
                shift = total
        runs.append((col + shift, text, owner, occ))
        cells = max(cells, col + shift + len(text))
    runs.sort(key=lambda r: r[0])
    return runs, inlays, cells


class Display:
    """What is on screen for a frame, at the current scroll: one merged mobject per line, and one mobject per inlay.

    Line mobjects are keyed by line, with the content key they were built from, so that unchanged lines can stay on
    screen (untouched) from one step to the next."""

    def __init__(self, index, lines):
        self.index = index  # the frame index
        self.lines = set(lines)  # the lines that were built (lines out of view are culled)
        self.line_mobs = {}  # line -> (content key, mobject)
        self.inlay_mobs = {}  # (line, vcol, kind, text, owner, occurrence) -> mobject
        self.panel = None  # (content key, mobject): the background and title of the memory panel
        self.arrow_mobs = {}  # edge inlay (owner, text, occurrence) -> (geometry key, mobject)

    def all(self):
        res = [m for _, m in self.line_mobs.values()] + list(self.inlay_mobs.values()) + [m for _, m in self.arrow_mobs.values()]
        if self.panel is not None:
            res.append(self.panel[1])
        return res

    def code_mobs(self):
        """The mobjects that scroll with the code (not those of the memory panel)."""
        return [m for line, (_, m) in self.line_mobs.items() if line < PANEL_BASE] + \
            [m for key, m in self.inlay_mobs.items() if key[0] < PANEL_BASE] + [m for _, m in self.arrow_mobs.values()]

    def group(self):
        return VGroup(*self.all())


class DecompilationScene(Scene):
    SCENE_NAME = None
    DATA = None

    # -----------------------------------------------------------------------------------------------------------------
    # setup
    # -----------------------------------------------------------------------------------------------------------------

    def setup(self):
        self.scene_data = self.DATA["scenes"][self.SCENE_NAME]
        # Synthetic lines and frames (compacted frames) are appended to these
        self.line_table = list(self.scene_data["lines"])
        self.frame_lines = [list(f) for f in self.scene_data["frames"]]
        self.lineage = self.scene_data.get("lineage", {})
        self.frame_memory = {int(k): v for k, v in self.scene_data.get("memory", {}).items()}
        for index, event in enumerate(self.scene_data["events"]):
            for step in event.get("steps", []):
                step["_event"] = index
        self._changes_cache = {}
        self._bounds = {}  # (src, dst) -> the corresponding changed regions, between the common prefix and suffix
        self._line_layouts = {}  # line id -> layout
        self._line_sigs = {}  # line id -> signature
        self._fold_members = {}  # line id of a fold line -> the line ids it stands for
        self._edges_cache = {}  # frame index -> edges
        self.gutter = 0.0  # cells left of the code, for the arrows of edges
        self.arrows_on = False

        # The gutter for arrows is as wide as the most columns any frame needs, while arrows are shown
        arrow_frames = set()
        for event in self.scene_data["events"]:
            if event.get("phase") in ARROW_PHASES:
                if "frame" in event:
                    arrow_frames.add(event["frame"])
                for step in event.get("steps", []):
                    arrow_frames.update((step["from"], step["to"]))
        layouts = [self._frame_edges(i) for i in arrow_frames]
        self.arrows_exist = any(layouts)
        leftmost = min([edge[4] for edges in layouts for edge in edges] + [0])
        self.arrow_min_column = max(leftmost, -MAX_ARROW_COLUMNS)
        self.arrow_gutter = -self.arrow_min_column * ARROW_COLUMN + 0.6 if self.arrow_min_column < 0 else 0.0
        arrow_lines = {line for i in arrow_frames for line in self.frame_lines[i]}

        # The font is sized for almost all lines to fit. The few longest lines (such as a switch with dozens of
        # successor edges) would make everything unreadable, so they run off the right edge instead.
        widths = sorted(self._line_layout(i)[2] + (self.arrow_gutter if i in arrow_lines else 0)
                        for i in range(len(self.line_table)))
        max_cells = max(MIN_FIT_CELLS, widths[int((len(widths) - 1) * FIT_PERCENTILE)] if widths else 0)
        self.font_size = self._fit_font_size(max_cells)
        self._measure()
        self.base_font_size, self.base_cell, self.base_line_height = self.font_size, self.cell, self.line_height
        self.zoom = 1.0
        self.phase_name = None
        self.stage_detail = ""
        self.stage_description = ""
        self.shown_detail = ""
        self.pace = 1.0  # of the step being played
        self._marks = []  # highlights of a "mark" step, until the next step
        self._fold_count = 0
        self._fold_ids = {}

        self.scroll = 0.0  # vertical scroll of the code, in scene units
        self.hscroll = 0.0  # horizontal scroll of the code, in scene units
        self.current = None  # the Display on screen
        self.title = None
        self.phase_label = None
        self._glyph_cache = {}  # (char, font size) -> outlines
        self._advance_cache = {self.font_size: self.cell}
        self._line_cache = {}  # (font size, runs) -> outlines of a line
        self._line_index = {}  # frame index -> (runs by line, inlays by line, owners by line), recently used only
        # Mobjects drawn above the code. The OpenGL renderer ignores z_index and draws in insertion order, so these are
        # kept at the end of the mobject list.
        self._overlay = []

    # -----------------------------------------------------------------------------------------------------------------
    # draw order
    # -----------------------------------------------------------------------------------------------------------------

    def add(self, *mobjects):
        super().add(*mobjects)
        overlay = getattr(self, "_overlay", None)
        if overlay:
            ids = {id(m) for m in overlay}
            present = {id(m) for m in self.mobjects}
            self.mobjects = [m for m in self.mobjects if id(m) not in ids] + [m for m in overlay if id(m) in present]
        return self

    def _add_overlay(self, *mobjects):
        self._overlay.extend(mobjects)
        self.add(*mobjects)

    def _remove_overlay(self, *mobjects):
        ids = {id(m) for m in mobjects}
        self._overlay = [m for m in self._overlay if id(m) not in ids]
        self.remove(*mobjects)

    def _fit_font_size(self, max_cells):
        available = config.frame_width - 2 * MARGIN_X
        # Measure the advance width at a reference size, then scale linearly
        ref = 20
        advance = self._advance(ref)
        size = ref * available / (advance * max_cells)
        return max(MIN_CODE_FONT_SIZE, min(MAX_CODE_FONT_SIZE, size))

    @staticmethod
    def _advance(font_size):
        a = Text("M", font=FONT, font_size=font_size)
        b = Text("M" * 41, font=FONT, font_size=font_size)
        return (b.width - a.width) / 40

    def _measure(self):
        self.cell = self._advance(self.font_size)
        probe = Text("█", font=FONT, font_size=self.font_size)
        self.line_height = probe.height * 1.12
        self.code_left = -config.frame_width / 2 + MARGIN_X
        self.code_top = config.frame_height / 2 - CODE_TOP
        self.visible_height = config.frame_height - CODE_TOP - 0.6
        # The memory panel keeps the size of the unzoomed code, up to a maximum
        if not hasattr(self, "panel_font_size"):
            self.panel_font_size = min(self.font_size, PANEL_MAX_FONT_SIZE)
            self.panel_cell = self._advance(self.panel_font_size)
            self.panel_line_height = self.line_height * self.panel_font_size / self.font_size
            self.panel_right = config.frame_width / 2 - 0.15
            self.panel_left = self.panel_right - PANEL_WIDTH
            self.panel_top = self.code_top + 0.05
            self.panel_header = DETAIL_FONT_SIZE / 48 * 0.75
            self.panel_cells = int((PANEL_WIDTH - 0.3) / self.panel_cell)
            self.panel_rows = max(1, int((self.visible_height - self.panel_header - 0.2) / self.panel_line_height))

    # -----------------------------------------------------------------------------------------------------------------
    # glyphs
    #
    # The font is monospaced and ligatures are disabled, so a character's outline is the same at every column. Each
    # character is laid out once per font size, relative to a full block sentinel (which gives every glyph the same
    # horizontal and vertical reference, including glyphs that overhang their cell), and lines are assembled by
    # shifting copies of those outlines to their column.
    # -----------------------------------------------------------------------------------------------------------------

    def _glyph_template(self, char, font_size):
        """The outlines (point arrays) of a character, relative to the left of its cell and the top of its line."""
        key = (char, font_size)
        template = self._glyph_cache.get(key)
        if template is None:
            if char.isspace():
                template = []
            else:
                glyphs = Text("█" + char, font=FONT, font_size=font_size, disable_ligatures=True).submobjects
                sentinel = glyphs[0]
                origin = np.array([sentinel.get_left()[0] + self._cell_at(font_size), sentinel.get_top()[1], 0.0])
                template = [g.points - origin for g in glyphs[1:]]
            self._glyph_cache[key] = template
        return template

    def _cell_at(self, font_size):
        cell = self._advance_cache.get(font_size)
        if cell is None:
            cell = self._advance(font_size)
            self._advance_cache[font_size] = cell
        return cell

    def _run_points(self, runs, font_size=None):
        """The outlines of runs [(vcol, text)] on one line: x relative to column 0, y relative to the top of the line."""
        font_size = font_size or self.font_size
        key = (font_size, tuple(runs))
        points = self._line_cache.get(key)
        if points is None:
            cell = self._cell_at(font_size)
            parts = []
            for vcol, text in runs:
                for i, char in enumerate(text):
                    for outline in self._glyph_template(char, font_size):
                        parts.append(outline + np.array([(vcol + i) * cell, 0.0, 0.0]))
            points = np.concatenate(parts) if parts else np.zeros((0, 3))
            self._line_cache[key] = points
        return points

    def _geometry(self, line):
        """(x of column 0, y of the top of the line, font size, cell width, line height) of a code line or panel row,
        at the current scroll."""
        if line >= PANEL_BASE:
            row = line - PANEL_BASE
            return (self.panel_left + 0.15, self.panel_top - self.panel_header - row * self.panel_line_height,
                    self.panel_font_size, self.panel_cell, self.panel_line_height)
        return (self.code_left + self.gutter * self.cell - self.hscroll, self.code_top - line * self.line_height + self.scroll,
                self.font_size, self.cell, self.line_height)

    def _piece(self, runs, line, color=None):
        """A single mobject holding the glyphs of runs [(vcol, text)] on a line, or None if they have no glyphs."""
        if color is None:
            color = FOLD_COLOR if len(runs) == 1 and runs[0][1] == FOLD_TEXT else TEXT_COLOR
        x, y, font_size, _, _ = self._geometry(line)
        points = self._run_points(tuple(runs), font_size)
        if len(points) == 0:
            return None
        mob = _glyph_class()(fill_color=color, fill_opacity=1, stroke_width=0)
        mob.set_points(points + np.array([x, y, 0.0]))
        if line >= PANEL_BASE:
            _z(mob, 6)
        return mob

    # -----------------------------------------------------------------------------------------------------------------
    # frame rendering
    # -----------------------------------------------------------------------------------------------------------------

    def _line_layout(self, line_id):
        layout = self._line_layouts.get(line_id)
        if layout is None:
            layout = _layout_line(self.line_table[line_id])
            self._line_layouts[line_id] = layout
        return layout

    def _line_count(self, index):
        return len(self.frame_lines[index])

    def _lines_of(self, index):
        """Returns (runs by line, inlays by line, owners by line) of a frame. Runs are (line, vcol, text, owner, occ)
        and inlays (line, vcol, kind, text, owner, occ)."""
        cached = self._line_index.pop(index, None)
        if cached is None:
            runs_by_line, inlays_by_line, owners = {}, {}, {}
            numbered = list(enumerate(self.frame_lines[index]))
            numbered += [(PANEL_BASE + row, line_id) for row, line_id in enumerate(self._panel_lines(index))]
            for line, line_id in numbered:
                runs, inlays, _ = self._line_layout(line_id)
                if line >= PANEL_BASE:
                    runs, inlays = self._truncate(runs, inlays)
                if runs:
                    runs_by_line[line] = [(line,) + r for r in runs]
                if inlays:
                    inlays_by_line[line] = [(line,) + i for i in inlays]
                line_owners = {r[2] for r in runs} | {i[3] for i in inlays}
                if line_owners:
                    owners[line] = line_owners
            cached = (runs_by_line, inlays_by_line, owners)
            if len(self._line_index) >= 48:
                del self._line_index[next(iter(self._line_index))]
        self._line_index[index] = cached  # most recently used last
        return cached

    def _panel_lines(self, index):
        """The line ids of the memory panel rows of a frame (only as many rows as fit on screen)."""
        memory = self.frame_memory.get(index)
        return memory["lines"][:self.panel_rows] if memory else []

    def _panel_rows(self, index):
        """The line numbers of the memory panel rows of a frame, which are always on screen."""
        return {PANEL_BASE + row for row in range(len(self._panel_lines(index)))}

    def _truncate(self, runs, inlays):
        """Cuts a panel row to the width of the panel."""
        if not runs or max(r[0] + len(r[1]) for r in runs) <= self.panel_cells:
            return runs, inlays
        kept = [r for r in runs if r[0] + len(r[1]) <= self.panel_cells - 1]
        end = max([r[0] + len(r[1]) for r in kept] + [0])
        kept.append((end, "…", runs[-1][2], 0))
        return kept, [i for i in inlays if i[0] < self.panel_cells - 1]

    def _visible_lines(self, index, scroll):
        """The lines of a frame that are in view at the given scroll, plus a margin."""
        first = int(math.floor(scroll / self.line_height)) - CULL_MARGIN
        last = int(math.ceil((scroll + self.visible_height) / self.line_height)) + CULL_MARGIN
        return set(range(max(0, first), min(self._line_count(index), last + 1)))

    def _lines_with_owners(self, index, owners):
        return {line for line, line_owners in self._lines_of(index)[2].items() if not line_owners.isdisjoint(owners)}

    @staticmethod
    def _cause_targets(causes):
        """The nodes and the single inlays ((owner, text)) that causes point at. A key selects a single inlay of a node
        as "key⟨text⟩"."""
        owners, inlays = set(), set()
        for cause in causes or []:
            for key in cause["keys"]:
                if key.endswith("⟩") and "⟨" in key:
                    owner, _, text = key[:-1].partition("⟨")
                    inlays.add((owner, text))
                else:
                    owners.add(key)
        return owners, inlays

    def _cause_lines(self, index, causes):
        """The lines of a frame that show what the given causes point at."""
        if not causes:
            return set()
        owners, inlays = self._cause_targets(causes)
        runs_by_line, inlays_by_line, _ = self._lines_of(index)
        lines = {line for line, runs in runs_by_line.items() if line < PANEL_BASE and any(r[3] in owners for r in runs)}
        lines |= {line for line, items in inlays_by_line.items()
                  if line < PANEL_BASE and any(i[4] in owners or (i[4], i[3]) in inlays for i in items)}
        return lines

    def _owners_on(self, index, lines):
        owners = set()
        line_owners = self._lines_of(index)[2]
        for line in lines:
            owners |= line_owners.get(line, set())
        return owners

    @staticmethod
    def _line_key(line_runs):
        return tuple((r[1], r[2]) for r in line_runs)

    def build_frame(self, index, lines=None, reuse=None):
        """Builds the display of the given lines of a frame (by default, the lines in view), and its memory panel.
        Lines and inlays of the `reuse` display that are identical and at the same place are reused instead of
        rebuilt."""
        if lines is None:
            lines = self._visible_lines(index, self.scroll)
        lines = set(lines) | self._panel_rows(index)
        runs_by_line, inlays_by_line, _ = self._lines_of(index)
        result = Display(index, lines)
        result.panel = self._panel(index, reuse.panel if reuse is not None else None)
        result.arrow_mobs = self._frame_arrows(index, reuse.arrow_mobs if reuse is not None else None)
        for line in lines:
            line_runs = runs_by_line.get(line)
            if line_runs:
                key = self._line_key(line_runs)
                existing = reuse.line_mobs.get(line) if reuse is not None else None
                if existing is not None and existing[0] == key:
                    result.line_mobs[line] = existing
                else:
                    mob = self._piece(key, line)
                    if mob is not None:
                        result.line_mobs[line] = (key, mob)
            for inlay in inlays_by_line.get(line, []):
                key = tuple(inlay)
                mob = reuse.inlay_mobs.get(key) if reuse is not None else None
                result.inlay_mobs[key] = mob if mob is not None else self._inlay(*inlay[:4])
        return result

    # -----------------------------------------------------------------------------------------------------------------
    # arrows of edges
    # -----------------------------------------------------------------------------------------------------------------

    def _frame_edges(self, index):
        """The edges of a frame whose source and target are both shown, as [(edge inlay key, source line, target line,
        is exception edge, column, source end, target end)] (see _layout_arrows). An edge is an inlay "→<target>" or
        "exc→<target>", and its target the line with the ID inlay <target> (a statement id or a block name). Edges in
        folded lines start or end at their fold line."""
        lines = self.frame_lines[index]
        cache_key = tuple(lines)
        cached = self._edges_cache.get(cache_key)
        if cached is not None:
            return cached
        targets, sources = {}, []
        for pos, line_id in enumerate(lines):
            for member in self._fold_members.get(line_id, (line_id,)):
                for _, kind, text, owner, occ in self.line_table[member][1]:
                    if kind == "ID":
                        targets.setdefault(text, pos)
                    elif kind == "FLOW" and text.split("→", 1)[0] in ("", "exc", "else") and "→" in text:
                        sources.append(((owner, text, occ), pos, text.split("→", 1)[1], text.startswith("exc")))
        edges = []
        for key, pos, name, exc in sources:
            target = targets.get(name)
            if target is None or (target == pos and lines[pos] in self._fold_members):
                continue  # not shown, or within a fold
            edges.append((key, pos, target, exc))
        first_cols = [self._first_vcol(line_id) for line_id in lines]
        layout = _layout_arrows([(s, t) for _, s, t, _ in edges], first_cols)
        result = [edge + placed for edge, placed in zip(edges, layout)]
        self._edges_cache[cache_key] = result
        return result

    def _first_vcol(self, line_id):
        """The visual column of the first token or inlay of a line, or None if it is empty."""
        runs, inlays, _ = self._line_layout(line_id)
        cols = [r[0] for r in runs if r[1].strip()] + [i[0] for i in inlays]
        return min(cols) if cols else None

    def _frame_arrows(self, index, reuse=None):
        """The arrows of the edges of a frame, at the current scroll: {edge inlay key: (geometry key, mobject)}.
        Arrows of `reuse` with the same geometry are reused."""
        if not self.arrows_on:
            return {}
        lines = self.frame_lines[index]
        result = {}
        for key, source, target, exc, column, source_end, target_end in self._frame_edges(index):
            column = max(column, self.arrow_min_column)
            geometry = (source, target, column, self._first_vcol(lines[source]) or 0, self._first_vcol(lines[target]) or 0,
                        exc, source_end, target_end, self.font_size, self.gutter)
            existing = reuse.get(key) if reuse is not None else None
            if existing is not None and existing[0] == geometry:
                result[key] = existing
            else:
                result[key] = (geometry, self._arrow(*geometry[:8]))
        return result

    def _arrow(self, source, target, column, source_vcol, target_vcol, exc, source_end, target_end):
        x0, top_s, _, cell, line_height = self._geometry(source)
        top_t = self._geometry(target)[1]
        ys = top_s - source_end[0] * line_height
        yt = top_t - target_end[0] * line_height
        xs = x0 + source_vcol * cell - 0.3 * cell
        xt = x0 + target_vcol * cell - 0.2 * cell
        xc = x0 + column * ARROW_COLUMN * cell
        # The tip fits between the ends above and below it
        tip_length, tip_width = 0.55 * cell, min(0.22, 0.4 / (target_end[1] + 1)) * line_height
        color = ARROW_COLORS["exception" if exc else "regular"]
        width = max(0.8, ARROW_WIDTH * self.font_size / self.base_font_size) if hasattr(self, "base_font_size") else ARROW_WIDTH
        path = VMobject()
        path.set_points_as_corners([[xs, ys, 0], [xc, ys, 0], [xc, yt, 0], [xt - tip_length, yt, 0]])
        path.set_stroke(color, width=width, opacity=ARROW_OPACITY).set_fill(opacity=0)
        tip = Polygon([xt, yt, 0], [xt - tip_length, yt + tip_width, 0], [xt - tip_length, yt - tip_width, 0])
        tip.set_fill(color, opacity=ARROW_OPACITY).set_stroke(width=0)
        return VGroup(path, tip)

    def _arrow_anims(self, index):
        """Animations of the arrows from the current frame to another frame (at the current scroll). Returns (anims,
        arrows of the other frame)."""
        old = self.current.arrow_mobs
        new = self._frame_arrows(index, old)
        anims = []
        for key, (_, mob) in new.items():
            entry = old.get(key)
            if entry is None:
                anims.append(Create(mob))
            elif entry[1] is not mob:
                anims.append(ReplacementTransform(entry[1], mob))
        anims += [FadeOut(mob) for key, (_, mob) in old.items() if key not in new]
        return anims, new

    def _phase_layout(self, phase):
        """(gutter, whether arrows are shown) in a phase."""
        on = phase in ARROW_PHASES and self.arrows_exist
        return (self.arrow_gutter if on else 0.0), on

    def _panel(self, index, reuse=None):
        """The background and title of the memory panel of a frame, as (content key, mobject), or None."""
        memory = self.frame_memory.get(index)
        if not memory:
            return None
        rows = len(self._panel_lines(index))
        key = (memory["title"], rows)
        if reuse is not None and reuse[0] == key:
            return reuse
        height = self.panel_header + rows * self.panel_line_height + 0.15
        box = Rectangle(width=PANEL_WIDTH, height=height, stroke_width=1.5, stroke_color=PANEL_BORDER)
        box.set_fill(PANEL_COLOR, opacity=1)
        box.move_to([(self.panel_left + self.panel_right) / 2, self.panel_top - height / 2, 0])
        title = Text(memory["title"], font=FONT, font_size=DETAIL_FONT_SIZE * 0.8, color=DETAIL_COLOR, slant=ITALIC)
        title.move_to([self.panel_left + 0.15 + title.width / 2, self.panel_top - self.panel_header / 2, 0])
        _z(box, 5)
        _z(title, 6)
        return key, VGroup(box, title)

    def _line_top(self, line, scroll):
        return self.code_top - line * self.line_height + scroll

    def _inlay_box(self, line, vcol, text):
        """The (center x, center y, width, height) of an inlay at the current scroll."""
        x0, top, _, cell, line_height = self._geometry(line)
        width = _inlay_cells(text) * cell - cell * 0.3
        height = line_height * 0.82
        x = x0 + vcol * cell + cell * 0.15 + width / 2
        y = top - line_height / 2 + line_height * 0.04
        return x, y, width, height

    def _inlay(self, line, vcol, kind, text):
        color = INLAY_COLORS.get(kind, GREY)
        x, y, width, height = self._inlay_box(line, vcol, text)
        box = RoundedRectangle(corner_radius=min(0.08, height / 3), width=width, height=height)
        box.set_fill(color, opacity=0.14).set_stroke(color, width=1, opacity=0.6)
        box.move_to([x, y, 0])
        size = self._geometry(line)[2] * INLAY_SCALE
        key = ("inlay", size, text)
        points = self._line_cache.get(key)
        if points is None:
            cell = self._cell_at(size)
            parts = [o + np.array([i * cell, 0.0, 0.0]) for i, c in enumerate(text) for o in self._glyph_template(c, size)]
            points = np.concatenate(parts) if parts else np.zeros((0, 3))
            if len(points):
                points = points - (points.min(axis=0) + points.max(axis=0)) / 2  # centered on the origin
            self._line_cache[key] = points
        if len(points) == 0:
            return VGroup(box, VGroup())
        label = _glyph_class()(fill_color=color, fill_opacity=1, stroke_width=0)
        label.set_points(points + np.array([x, y, 0.0]))
        if label.width > width * 0.94:
            label.scale_to_fit_width(width * 0.94)
        group = VGroup(box, label)
        if line >= PANEL_BASE:
            _z(group, 6)
        return group

    # -----------------------------------------------------------------------------------------------------------------
    # scrolling
    # -----------------------------------------------------------------------------------------------------------------

    def _focus_lines(self, index, focus):
        return [line for line, owners in self._lines_of(index)[2].items() if line < PANEL_BASE and not owners.isdisjoint(focus)]

    def _exact_sig(self, line_id):
        """What a line shows and which nodes show it, at its columns."""
        runs, inlays, _ = self._line_layout(line_id)
        return tuple(runs), tuple(inlays)

    def _display_sig(self, line_id):
        """What a line shows: its tokens and inlays, without their owners."""
        runs, inlays, _ = self._line_layout(line_id)
        return tuple((r[0], r[1]) for r in runs), tuple((i[0], i[1], i[2]) for i in inlays)

    def _changes(self, src, dst):
        """The lines that differ between two frames, as (changed lines of src, changed lines of dst), by longest
        common subsequence of what the lines show."""
        key = (src, dst)
        cached = self._changes_cache.get(key)
        if cached is not None:
            return cached
        a, b = self.frame_lines[src], self.frame_lines[dst]
        sa = [self._display_sig(i) for i in a]
        sb = [self._display_sig(i) for i in b]
        start = 0
        while start < len(sa) and start < len(sb) and sa[start] == sb[start]:
            start += 1
        end_a, end_b = len(sa), len(sb)
        while end_a > start and end_b > start and sa[end_a - 1] == sb[end_b - 1]:
            end_a, end_b = end_a - 1, end_b - 1
        changed_a, changed_b = set(range(start, end_a)), set(range(start, end_b))
        n, m = end_a - start, end_b - start
        if 0 < n and 0 < m and n * m <= 1_000_000:
            ma, mb = sa[start:end_a], sb[start:end_b]
            dp = [[0] * (m + 1) for _ in range(n + 1)]
            for i in range(n - 1, -1, -1):
                row, below = dp[i], dp[i + 1]
                for j in range(m - 1, -1, -1):
                    row[j] = below[j + 1] + 1 if ma[i] == mb[j] else max(below[j], row[j + 1])
            i = j = 0
            while i < n and j < m:
                if ma[i] == mb[j]:
                    changed_a.discard(start + i)
                    changed_b.discard(start + j)
                    i, j = i + 1, j + 1
                elif dp[i + 1][j] >= dp[i][j + 1]:
                    i += 1
                else:
                    j += 1
        result = (changed_a, changed_b)
        self._bounds[key] = ((start, end_a - 1), (start, end_b - 1))
        if len(self._changes_cache) > 256:
            self._changes_cache.clear()
        self._changes_cache[key] = result
        return result

    def _change_lines(self, step):
        """The lines of the changed region of a step, in its two frames: the lines that differ, or else (for changes
        that don't show, such as new owners) the lines of the focused nodes."""
        changed_a, changed_b = self._changes(step["from"], step["to"])
        causes = self._cause_lines(step["from"], step.get("causes"))
        if changed_a or changed_b:
            return sorted(changed_a | causes), sorted(changed_b)
        focus = set(step.get("focus", []))
        return sorted(set(self._focus_lines(step["from"], focus)) | causes), self._focus_lines(step["to"], focus)

    def _changed_columns(self, step):
        """The range of visual columns [first, end) of the tokens that change in a step, or None."""
        changed_a, changed_b = self._change_lines(step)
        runs_a, inlays_a, _ = self._lines_of(step["from"])
        runs_b, inlays_b, _ = self._lines_of(step["to"])

        def cells(lines, runs, inlays):
            res = set()
            for line in lines:
                res |= {(r[1], r[2]) for r in runs.get(line, [])}
                res |= {(i[1], i[3]) for i in inlays.get(line, [])}
            return res

        a, b = cells(changed_a, runs_a, inlays_a), cells(changed_b, runs_b, inlays_b)
        diff = a ^ b
        if not diff:
            return None
        return min(c for c, _ in diff), max(c + len(t) for c, t in diff)

    def _scroll_for(self, step):
        """Picks a scroll offset (vertical, horizontal) so that the changed region of the step is visible."""
        total_lines = max(self._line_count(step["from"]), self._line_count(step["to"]))
        max_scroll = max(0.0, total_lines * self.line_height - self.visible_height)
        lines_a, lines_b = self._change_lines(step)
        lines = lines_a + lines_b
        scroll = self.scroll
        if lines and max_scroll > 0:
            top = min(lines) * self.line_height
            bottom = (max(lines) + 1) * self.line_height
            if not (top >= self.scroll and bottom <= self.scroll + self.visible_height):
                if bottom - top <= self.visible_height:
                    scroll = (top + bottom) / 2 - self.visible_height / 2
                else:
                    # Too tall to show at once (a step that changes the whole method): start at its top
                    scroll = top - self.line_height
        scroll = max(0.0, min(max_scroll, scroll))

        # Horizontally: only when the change is past the right edge, as far as needed to show its end
        hscroll = 0.0
        columns = self._changed_columns(step)
        if columns is not None:
            visible_cells = (config.frame_width - 2 * MARGIN_X) / self.cell - self.gutter
            first, end = columns
            if end > visible_cells:
                shift = end + HSCROLL_MARGIN - visible_cells
                hscroll = max(0.0, min(shift, first - HSCROLL_MARGIN)) * self.cell
        return scroll, hscroll

    def _replace_current(self, display):
        """Swaps the display on screen for another one, without animation. Mobjects in both are left alone."""
        keep = {id(m) for m in display.all()}
        self.remove(*[m for m in self.current.all() if id(m) not in keep])
        old = {id(m) for m in self.current.all()}
        self.add(*[m for m in display.all() if id(m) not in old])
        self.current = display

    def _ensure_lines(self, lines):
        """Adds the given lines of the current frame to the display, if missing."""
        if not lines <= self.current.lines:
            self._replace_current(self.build_frame(self.current.index, self.current.lines | lines, reuse=self.current))

    def _scroll_to(self, target, lines):
        """Scrolls to the given (vertical, horizontal) offset. `lines` are the lines of the current frame that must
        exist after scrolling."""
        scroll, hscroll = target
        if abs(scroll - self.scroll) < 1e-6 and abs(hscroll - self.hscroll) < 1e-6:
            self._ensure_lines(lines)
            return
        # Build what is in view before, during and after the scroll
        self._ensure_lines(lines | self._visible_lines(self.current.index, scroll))
        delta, hdelta = scroll - self.scroll, hscroll - self.hscroll
        self.scroll, self.hscroll = scroll, hscroll
        group = VGroup(*self.current.code_mobs())
        self.play(group.animate.shift(UP * delta + LEFT * hdelta), run_time=SCROLL_TIME)
        # Playing added the temporary group to the scene, keep only the individual mobjects
        self.remove(group)
        self.add(*self.current.all())

    # -----------------------------------------------------------------------------------------------------------------
    # titles
    # -----------------------------------------------------------------------------------------------------------------

    def _title_mobjects(self, name, detail, description=""):
        title = Text(name, font=FONT, font_size=TITLE_FONT_SIZE, color=TITLE_COLOR, weight=BOLD)
        title.to_edge(UP, buff=0.2)
        if title.width > config.frame_width - 1:
            title.scale_to_fit_width(config.frame_width - 1)
        group = VGroup(title, self._detail_mobject(title, detail), self._description_mobject(title, description))
        _z(group, 20)
        self.shown_detail = detail
        return group

    @staticmethod
    def _description_mobject(title, description):
        """The description of the stage, on its own line below the detail line (which may be empty)."""
        if not description:
            return VGroup()
        text = Text(description, font=FONT, font_size=DESCRIPTION_FONT_SIZE, color=DESCRIPTION_COLOR, slant=ITALIC)
        if text.width > config.frame_width - 1:
            text.scale_to_fit_width(config.frame_width - 1)
        detail_height = Text("Ag", font=FONT, font_size=DETAIL_FONT_SIZE).height
        return text.next_to(title, DOWN, buff=0.08 + detail_height + 0.08)

    @staticmethod
    def _detail_mobject(title, detail):
        if not detail:
            return VGroup()
        detail_text = Text(detail, font=FONT, font_size=DETAIL_FONT_SIZE, color=DETAIL_COLOR)
        if detail_text.width > config.frame_width - 1:
            detail_text.scale_to_fit_width(config.frame_width - 1)
        return detail_text.next_to(title, DOWN, buff=0.08)

    def _show_label(self, label):
        """Shows a step label (or the stage detail, for steps without a label) below the title, instantly."""
        text = label or self.stage_detail
        if text == self.shown_detail or self.title is None:
            return
        old = self.title
        new = VGroup(old[0], self._detail_mobject(old[0], text), old[2])
        _z(new, 20)
        self._remove_overlay(old)
        self._add_overlay(new)
        self.title = new
        self.shown_detail = text

    def swap_title(self, name, detail, description=""):
        """Moves the current title left while fading it out, and the new title in from the right while fading it in,
        in TITLE_SWAP_TIME overall."""
        self.stage_detail = detail
        self.stage_description = description
        new = self._title_mobjects(name, detail, description)
        new.shift(RIGHT * TITLE_SHIFT).set_opacity(0)
        anims = [new.animate.shift(LEFT * TITLE_SHIFT).set_opacity(1)]
        old = self.title
        if old is not None:
            anims.append(old.animate.shift(LEFT * TITLE_SHIFT).set_opacity(0))
        self._overlay.append(new)
        self.play(*anims, run_time=TITLE_SWAP_TIME, rate_func=linear)
        if old is not None:
            self._remove_overlay(old)
        self.title = new

    def set_phase(self, phase, animate=True):
        self.phase_name = phase
        label = Text(phase, font=FONT, font_size=DETAIL_FONT_SIZE, color=DETAIL_COLOR, slant=ITALIC)
        label.to_corner(DL, buff=0.2)
        _z(label, 20)
        # The gutter for arrows opens or closes with the phase
        layout_anims = self._set_layout(*self._phase_layout(phase), animate=animate and self.phase_label is not None)
        if self.phase_label is None:
            self.phase_label = label
            self._add_overlay(label)
        elif animate:
            old = self.phase_label
            self._overlay.append(label)
            self.play(FadeTransform(old, label), *layout_anims, run_time=PHASE_TIME / 2)
            self._remove_overlay(old)
            self.add(label)
            if layout_anims:
                self.add(*self.current.all())
            self.phase_label = label
        else:
            self._remove_overlay(self.phase_label)
            self.phase_label = label
            self._add_overlay(label)

    def _set_layout(self, gutter, arrows_on, animate):
        """Changes the gutter and whether arrows are shown. Returns the animations of the display, if animated (the
        display is updated without animation otherwise)."""
        if abs(gutter - self.gutter) < 1e-9 and arrows_on == self.arrows_on:
            return []
        shift = (gutter - self.gutter) * self.cell
        self.gutter, self.arrows_on = gutter, arrows_on
        if self.current is None:
            return []
        if not animate:
            self._replace_current(self.build_frame(self.current.index, self.current.lines))
            return []
        old_arrows = [m for _, m in self.current.arrow_mobs.values()]
        code = [m for m in self.current.code_mobs() if all(m is not a for a in old_arrows)]
        new_arrows = self._frame_arrows(self.current.index)
        anims = [m.animate.shift(RIGHT * shift) for m in code]
        anims += [FadeOut(m) for m in old_arrows] + [FadeIn(m) for _, m in new_arrows.values()]
        self.current.arrow_mobs = new_arrows
        return anims

    # -----------------------------------------------------------------------------------------------------------------
    # steps
    # -----------------------------------------------------------------------------------------------------------------

    def apply_instant(self, step):
        self._replace_current(self.build_frame(step["to"], reuse=self.current))

    def _tokens(self, index, lines):
        """Tokens and inlays of the given lines of a frame: {(owner, text, occ): (line, vcol, text)} and
        {(owner, kind, text, occ): (line, vcol, kind, text, owner, occ)}."""
        runs_by_line, inlays_by_line, _ = self._lines_of(index)
        tokens, inlays = {}, {}
        for line in lines:
            for _, vcol, text, owner, occ in runs_by_line.get(line, []):
                tokens[(owner, text, occ)] = (line, vcol, text)
            for inlay in inlays_by_line.get(line, []):
                inlays[(inlay[4], inlay[2], inlay[3], inlay[5])] = tuple(inlay)
        return tokens, inlays

    def _plan(self, step, new_lines):
        """Matches the tokens of the current frame with those of the next one, using only the layout data.

        Returns a dict with:
          static: token keys at the same place in both frames (drawn as part of merged lines)
          moves: [(old key, new key)] tokens that move (including copies replacing their source)
          copies: [(old key, new key)] new tokens animated out of a source that stays
          morphs: [(old key, new key)] tokens of the same node whose text changed
          added, removed: token keys
          late_copies: [(new key, new key)] new tokens copied from a token that only appears in this step (e.g. a
                       value pushed on the stack by the instruction that builds it): animated out of it afterwards
          inlay_static, inlay_moves, inlay_copies, inlay_added, inlay_removed: the same for inlays (by full inlay
                       tuple), following the tokens of their node
          late_inlays: [(source inlay or None, inlay)] added inlays of the nodes of late copies"""
        old_tokens, old_inlays = self._tokens(self.current.index, self.current.lines)
        new_tokens, new_inlays = self._tokens(step["to"], new_lines)
        lineage = {} if step.get("no_lineage") else self.lineage
        plan = {"old_tokens": old_tokens, "new_tokens": new_tokens, "static": set(), "moves": [], "copies": [],
                "morphs": [], "added": [], "late_copies": [], "inlay_static": set(), "inlay_moves": [],
                "inlay_added": [], "inlay_removed": [], "inlay_copies": [], "late_inlays": []}
        consumed = set()
        for key, pos in new_tokens.items():
            if key in old_tokens:
                consumed.add(key)
                if old_tokens[key][:2] == pos[:2]:
                    plan["static"].add(key)
                else:
                    plan["moves"].append((key, key))
                continue
            owner, text, occ = key
            # The nearest node it was copied from that is shown, before or after the step
            source = next((s for s in ((o, text, occ) for o in lineage.get(owner, [])) if s in old_tokens or s in new_tokens), None)
            if source is not None and source not in old_tokens:
                plan["late_copies"].append((source, key))
            elif source is None:
                plan["added"].append(key)
            elif source in new_tokens or source in consumed:
                plan["copies"].append((source, key))  # the source stays: the node was duplicated
            else:
                plan["moves"].append((source, key))  # the source goes away: the copy replaces it
                consumed.add(source)
        removed = [k for k in old_tokens if k not in consumed]

        # Tokens of a node that is in both frames but whose text changed (e.g. a renamed variable) morph in order
        old_by_owner, new_by_owner = {}, {}
        for key in sorted(removed, key=lambda k: old_tokens[k][:2]):
            old_by_owner.setdefault(key[0], []).append(key)
        for key in sorted(plan["added"], key=lambda k: new_tokens[k][:2]):
            new_by_owner.setdefault(key[0], []).append(key)
        morphed = set()
        for owner, olds in old_by_owner.items():
            for old_key, new_key in zip(olds, new_by_owner.get(owner, [])):
                plan["morphs"].append((old_key, new_key))
                morphed.add(old_key)
                morphed.add(new_key)
        plan["removed"] = [k for k in removed if k not in morphed]
        plan["added"] = [k for k in plan["added"] if k not in morphed]

        # The inlays of a node whose tokens come from another node (a copy of it) come from that node's inlays, so
        # that they travel with the tokens instead of fading out and in
        token_source = {}
        for old_key, new_key in plan["moves"] + plan["copies"]:
            if old_key[0] != new_key[0]:
                token_source.setdefault(new_key[0], old_key[0])
        late_source = {key[0]: source[0] for source, key in plan["late_copies"]}
        taken = set()
        for key, inlay in new_inlays.items():
            old = old_inlays.get(key)
            if old is None:
                source = (token_source[key[0]],) + key[1:] if key[0] in token_source else None
                if source in old_inlays and source not in new_inlays and source not in taken:
                    plan["inlay_moves"].append((old_inlays[source], inlay))
                    taken.add(source)
                elif source in old_inlays:
                    plan["inlay_copies"].append((old_inlays[source], inlay))
                elif key[0] in late_source:
                    late = (late_source[key[0]],) + key[1:]
                    plan["late_inlays"].append((new_inlays.get(late), inlay))
                else:
                    plan["inlay_added"].append(inlay)
            elif old == inlay:
                plan["inlay_static"].add(inlay)
            else:
                plan["inlay_moves"].append((old, inlay))
        plan["inlay_removed"] = [inlay for key, inlay in old_inlays.items() if key not in new_inlays and key not in taken]
        return plan

    def _change_rect(self, step):
        """A highlight rectangle around what changes in the current frame (the changed lines, in view), or None."""
        changed_a, _ = self._changes(step["from"], step["to"])
        runs_by_line, inlays_by_line, _ = self._lines_of(self.current.index)
        boxes = []
        for line in changed_a:
            if line not in self.current.lines:
                continue
            x0, top, _, cell, line_height = self._geometry(line)
            for _, vcol, text, _, _ in runs_by_line.get(line, []):
                if text.strip():
                    boxes.append((x0 + vcol * cell, top - line_height, x0 + (vcol + len(text)) * cell, top))
            for inlay in inlays_by_line.get(line, []):
                x, y, w, h = self._inlay_box(*inlay[:2], inlay[3])
                boxes.append((x - w / 2, y - h / 2, x + w / 2, y + h / 2))
        if not boxes:
            return None
        buff = 0.06
        # Kept on screen (lines may run off its right edge)
        left, right = -config.frame_width / 2 + 0.1, config.frame_width / 2 - 0.1
        bottom, top = self.code_top - self.visible_height, self.code_top
        x0, y0 = max(left, min(b[0] for b in boxes) - buff), max(bottom, min(b[1] for b in boxes) - buff)
        x1, y1 = min(right, max(b[2] for b in boxes) + buff), min(top, max(b[3] for b in boxes) + buff)
        if x1 <= x0 or y1 <= y0:
            return None
        rect = RoundedRectangle(corner_radius=0.05, width=x1 - x0, height=y1 - y0, color=FOCUS_COLOR, stroke_width=2)
        rect.set_fill(FOCUS_COLOR, opacity=0.06)
        rect.move_to([(x0 + x1) / 2, (y0 + y1) / 2, 0])
        return rect

    def _highlight(self, step, run_time=HIGHLIGHT_TIME):
        if step.get("wide"):
            return None  # the whole method changes
        rect = self._change_rect(step)
        if rect is not None:
            self.play(Create(rect), run_time=run_time)
        return rect

    def _split(self, plan, focus, arc):
        """Prepares the screen for a step: lines whose tokens all stay keep their mobject, other lines are split into
        a merged piece of the tokens that stay and merged pieces of the tokens that move or fade.

        Returns (move pairs [(old mob, new mob, arc)], copy pairs, removed mobs, added mobs, static line pieces of the
        new frame {line: mob})."""
        old_tokens, new_tokens = plan["old_tokens"], plan["new_tokens"]
        static = plan["static"]
        plan["arc_centers"] = {}  # owner -> (old center, new center) of its first token moving on an arc

        # Group moving tokens that move together (same old line, new line and column shift) into one piece
        groups = {}
        for old_key, new_key in plan["moves"]:
            ol, oc, text = old_tokens[old_key]
            nl, nc, _ = new_tokens[new_key]
            on_arc = arc and old_key[0] in focus
            gkey = (ol, nl, nc - oc, on_arc, old_key[0] if on_arc else None)
            groups.setdefault(gkey, []).append((oc, nc, text))
        moves = []
        for (ol, nl, _, on_arc, owner), members in groups.items():
            members.sort()
            o = self._piece([(oc, t) for oc, _, t in members], ol)
            n = self._piece([(nc, t) for _, nc, t in members], nl)
            if o is not None and n is not None:
                moves.append((o, n, owner if on_arc else False))  # an arc move is marked by its owner
                if on_arc:
                    plan["arc_centers"].setdefault(owner, (o.get_center(), n.get_center()))
        for old_key, new_key in plan["morphs"]:
            ol, oc, otext = old_tokens[old_key]
            nl, nc, ntext = new_tokens[new_key]
            o, n = self._piece([(oc, otext)], ol), self._piece([(nc, ntext)], nl)
            if o is not None and n is not None:
                moves.append((o, n, False))
        copies = []
        for old_key, new_key in plan["copies"]:
            ol, oc, text = old_tokens[old_key]
            nl, nc, _ = new_tokens[new_key]
            o, n = self._piece([(oc, text)], ol), self._piece([(nc, text)], nl)
            if o is not None and n is not None:
                copies.append((o, n))
        removed_by_line, added_by_line = {}, {}
        for key in plan["removed"]:
            line, vcol, text = old_tokens[key]
            removed_by_line.setdefault(line, []).append((vcol, text))
        for key in plan["added"]:
            line, vcol, text = new_tokens[key]
            added_by_line.setdefault(line, []).append((vcol, text))
        removed, added = [], []
        plan["removed_lines"], plan["added_lines"] = {}, {}  # id(mob) -> line
        for line, runs in removed_by_line.items():
            if (m := self._piece(sorted(runs), line)) is not None:
                removed.append(m)
                plan["removed_lines"][id(m)] = line
        for line, runs in added_by_line.items():
            if (m := self._piece(sorted(runs), line)) is not None:
                added.append(m)
                plan["added_lines"][id(m)] = line

        # Old lines: keep the line mobject when all of its tokens stay, otherwise replace it by its static piece
        static_old_by_line, moving_lines = {}, set()
        for key, (line, vcol, text) in old_tokens.items():
            if key in static:
                static_old_by_line.setdefault(line, []).append((vcol, text))
            else:
                moving_lines.add(line)
        static_pieces = {}  # line -> mob, drawn unchanged during the step
        to_remove, to_add = [], []
        for line, (key, mob) in self.current.line_mobs.items():
            if line not in moving_lines:
                static_pieces[line] = mob
                continue
            to_remove.append(mob)
            runs = static_old_by_line.get(line)
            if runs:
                piece = self._piece(sorted(runs), line)
                if piece is not None:
                    static_pieces[line] = piece
                    to_add.append(piece)
        if to_remove:
            self.remove(*to_remove)
        # The pieces that are about to move or fade replace the parts of the old lines they came from
        self.add(*to_add, *[o for o, _, _ in moves], *removed)
        return moves, copies, removed, added, static_pieces

    def _finish(self, step, new_lines, static_pieces, step_mobs):
        """Replaces the pieces left by a step with whole line mobjects of the new frame. Lines that stayed whole and
        unchanged, and the inlays the step produced, are kept as they are."""
        reuse = Display(step["to"], new_lines)
        reuse.inlay_mobs = step_mobs["inlays"]
        reuse.panel = step_mobs.get("panel", self.current.panel)
        reuse.arrow_mobs = step_mobs.get("arrows", {})
        for line, entry in self.current.line_mobs.items():
            if static_pieces.get(line) is entry[1]:
                reuse.line_mobs[line] = entry  # build_frame only reuses it if the content is the same
        new = self.build_frame(step["to"], new_lines, reuse=reuse)
        final = {id(m) for m in new.all()}
        on_screen = step_mobs["pieces"] + list(static_pieces.values()) + self.current.all() + list(step_mobs["inlays"].values()) + \
            [m for _, m in step_mobs.get("arrows", {}).values()]
        self.remove(*[m for m in on_screen if id(m) not in final])
        shown = {id(m) for m in on_screen}
        self.add(*[m for m in new.all() if id(m) not in shown])
        self.current = new

    def _inlay_anims(self, plan, pulse, arc_owners=()):
        """Animations of the inlays. Inlays of the nodes in arc_owners move on the same arc as their tokens. Returns
        (anims, final inlay mobs by inlay, pieces to clean up)."""
        anims, final, pieces = [], {}, []
        for inlay in plan["inlay_static"]:
            final[inlay] = self.current.inlay_mobs[inlay]
        centers = plan.get("arc_centers", {})

        def path(owner):
            if owner not in arc_owners:
                return {}
            if owner in centers:
                return {"path_func": _follow_path(*centers[owner], -PI / 3)}
            return {"path_arc": -PI / 3}
        for old, new in plan["inlay_moves"]:
            o = self.current.inlay_mobs[old]
            n = self._inlay(*new[:4])
            anims.append(ReplacementTransform(o, n, **path(old[4])))
            final[new] = n
            pieces.append(o)
        for old, new in plan["inlay_copies"]:
            n = self._inlay(*new[:4])
            anims.append(TransformFromCopy(self.current.inlay_mobs[old], n, **path(old[4])))
            final[new] = n
        for inlay in plan["inlay_removed"]:
            o = self.current.inlay_mobs[inlay]
            anims.append(FadeOut(o, shift=DOWN * 0.1))
            pieces.append(o)
        for inlay in plan["inlay_added"]:
            n = self._inlay(*inlay[:4])
            anims.append(FadeIn(n, scale=1.4) if pulse else FadeIn(n, shift=UP * 0.1))
            final[inlay] = n
        return anims, final, pieces

    def play_step(self, step, run_time=STEP_TIME):
        if step.get("style") == "instant":
            self.apply_instant(step)
            return
        actions = self._actions(step)
        for i, (kind, value) in enumerate(actions):
            if kind == "zoom":
                self._zoom_to(value, self._zoom_reference(actions, i))
            else:
                self._play_one(value, run_time)

    def _play_one(self, step, run_time):
        style = step.get("style", "generic")
        self.pace = step.get("pace", 1.0)
        # A step with causes starts with the explanation of its first cause, and only names the transformation once
        # the causes were pointed out
        self._show_label(self._first_label(step))
        if style == "mark":
            self._play_mark(step)
            return
        highlight_time = HIGHLIGHT_TIME
        if step.get("fast"):
            run_time, highlight_time = min(run_time, FAST_STEP_TIME), FAST_HIGHLIGHT_TIME
        if style != "fold":
            run_time, highlight_time = run_time * self.pace, highlight_time * self.pace

        # Only lines in view are built. Also build the lines of every node that is in view in either frame, so that
        # nodes moving into or out of view animate instead of fading.
        target = self._scroll_for(step)
        scroll = target[0]
        src, dst = step["from"], step["to"]
        owners = self._owners_on(src, self._visible_lines(src, scroll)) | self._owners_on(dst, self._visible_lines(dst, scroll))
        if not step.get("no_lineage"):
            for owner in list(owners):
                owners.update(self.lineage.get(owner, []))
        src_lines = self._visible_lines(src, scroll) | self._lines_with_owners(src, owners) | self._panel_rows(src)
        new_lines = self._visible_lines(dst, scroll) | self._lines_with_owners(dst, owners) | self._panel_rows(dst)
        if self._marks and (abs(target[0] - self.scroll) > 1e-6 or abs(target[1] - self.hscroll) > 1e-6):
            self._clear_marks()  # they would be left behind by the scroll
        self._scroll_to(target, src_lines)
        if step.get("causes") and style != "fold":
            self._play_causes(step)

        if style == "fold":
            self._play_generic(step, new_lines, run_time=FOLD_TIME, highlight=False)
        elif style == "inlay_only":
            self._play_generic(step, new_lines, run_time=min(run_time, INLAY_STEP_TIME * self.pace), highlight=False, pulse_inlays=True)
        elif style == "stack_inline":
            self._play_generic(step, new_lines, run_time=run_time, highlight=True, arc=True, highlight_time=highlight_time)
        elif style == "expr_build":
            if step.get("fast"):
                # A single instruction: no highlight, it is the next instruction anyway
                self._play_expr_build(step, new_lines, run_time=INSTRUCTION_STEP_TIME * self.pace, highlight=False)
            else:
                self._play_expr_build(step, new_lines, run_time=run_time)
        else:
            self._play_generic(step, new_lines, run_time=run_time, highlight=True, highlight_time=highlight_time)
        if step.get("_hold"):
            self.wait(RESULT_HOLD * self.pace)

    @staticmethod
    def _first_label(step):
        if step.get("causes") and step.get("style") != "fold":
            return step["causes"][0]["label"]
        return step.get("label")

    # -----------------------------------------------------------------------------------------------------------------
    # compaction and zoom
    #
    # A step whose changed region (the lines of its focus, in either frame) doesn't fit on screen is played on
    # compacted frames instead: runs of lines that don't change (other than their indentation) are replaced by a
    # single FOLD_TEXT line. The step then becomes: compact, the step itself, expand. If the compacted region still
    # doesn't fit, the step itself is played zoomed out. Steps that fit on screen are played as they are.
    # -----------------------------------------------------------------------------------------------------------------

    def _actions(self, step):
        """The actions of a step: ("step", step) and ("zoom", factor). Deterministic (computed for a whole event at
        once), so that chunked renders can replay them."""
        if "_actions" not in step:
            self._event_actions(self.scene_data["events"][step["_event"]])
        return step["_actions"]

    def _event_actions(self, event):
        """Computes the actions of all steps of an event. When a step ends by expanding the lines it compacted and the
        next step starts by compacting lines, the two are merged into one change of the compacted lines, so that a run
        of tall steps doesn't expand and compact again between every two steps."""
        previous = None
        hold = event["type"] == "stage" and event.get("phase") in RESULT_HOLD_PHASES
        for step in event["steps"]:
            if hold and step.get("style") not in ("instant", "mark", "fold"):
                step["_hold"] = True
            if step.get("style") == "instant":
                step["_actions"] = []
                previous = None
                continue
            actions = self._compact(step) or [("step", step)]
            if previous is not None and previous[-1][0] == "step" and actions[0][0] == "step":
                expand, compact = previous[-1][1], actions[0][1]
                if expand.get("style") == "fold" and compact.get("style") == "fold" and expand["to"] == compact["from"]:
                    previous[-1] = ("step", dict(expand, to=compact["to"], label=compact.get("label")))
                    actions = actions[1:]
            step["_actions"] = actions
            previous = actions if actions else None

    def _visible_line_count(self):
        return max(1, int(self.visible_height / self.base_line_height))

    @staticmethod
    def _range(lines):
        return (min(lines), max(lines)) if lines else None

    def _line_sig(self, line_id):
        """What a line shows, ignoring its indentation: its tokens and inlays with columns relative to the first."""
        sig = self._line_sigs.get(line_id)
        if sig is None:
            runs, inlays, _ = self._line_layout(line_id)
            base = min([r[0] for r in runs] + [i[0] for i in inlays], default=0)
            sig = (tuple((r[0] - base,) + r[1:] for r in runs), tuple((i[0] - base,) + i[1:] for i in inlays))
            self._line_sigs[line_id] = sig
        return sig

    def _compact(self, step):
        if step.get("style") == "mark":
            return None
        focus = set(step.get("focus", []))
        src, dst = step["from"], step["to"]
        changed_a, changed_b = self._changes(src, dst)
        if changed_a or changed_b:
            # The same region of both frames: between the lines they have in common at the start and at the end
            ra, rb = self._bounds[(src, dst)]
        else:
            lines_a, lines_b = self._change_lines(step)
            ra, rb = self._range(lines_a), self._range(lines_b)
            if ra is None or rb is None:
                return None
        # What the step is based on is shown with it: its lines are part of the region, and never folded. They don't
        # change, so they are in the common start or end of the two frames, at the same distance from the change.
        cause_a = sorted(self._cause_lines(src, step.get("causes")))
        for line in cause_a:
            if line < ra[0]:
                ra, rb = (line, ra[1]), (rb[0] - (ra[0] - line), rb[1])
            elif line > ra[1]:
                ra, rb = (ra[0], line), (rb[0], rb[1] + (line - ra[1]))
        # The other ends of the arrows of the changed lines are never folded either, before or after the step: an arrow
        # into a fold wouldn't say where it goes
        lines_a, lines_b = self._change_lines(step)
        ends_a, ends_b = self._arrow_ends(step, src, lines_a), self._arrow_ends(step, dst, lines_b)
        for line in sorted(ends_a):
            if line < ra[0]:
                ra, rb = (line, ra[1]), (rb[0] - (ra[0] - line), rb[1])
            elif line > ra[1]:
                ra, rb = (ra[0], line), (rb[0], rb[1] + (line - ra[1]))
        for line in sorted(ends_b):
            if line < rb[0]:
                ra, rb = (ra[0] - (rb[0] - line), ra[1]), (line, rb[1])
            elif line > rb[1]:
                ra, rb = (ra[0], ra[1] + (line - rb[1])), (rb[0], line)
        visible = self._visible_line_count()
        if max(ra[1] - ra[0], rb[1] - rb[0]) + 1 <= visible:
            return None  # fits on screen

        # Lines that stay the same, by longest common subsequence of the two regions
        la = self.frame_lines[src][ra[0]:ra[1] + 1]
        lb = self.frame_lines[dst][rb[0]:rb[1] + 1]
        pairs = []
        if len(la) * len(lb) <= 2_000_000:
            # Steps that change the whole method (e.g. instructions moving into blocks) only fold lines that stay
            # exactly the same: folding lines that move would hide the change itself. Lines are matched by what they
            # show and which nodes show it, so that a fold always stands for the same lines in both frames
            sig = self._exact_sig if step.get("wide") else self._line_sig
            sa, sb = [sig(i) for i in la], [sig(i) for i in lb]
            n, m = len(sa), len(sb)
            dp = [[0] * (m + 1) for _ in range(n + 1)]
            for i in range(n - 1, -1, -1):
                row, below = dp[i], dp[i + 1]
                for j in range(m - 1, -1, -1):
                    row[j] = below[j + 1] + 1 if sa[i] == sb[j] else max(below[j], row[j + 1])
            i = j = 0
            while i < n and j < m:
                if sa[i] == sb[j]:
                    pairs.append((i, j))
                    i, j = i + 1, j + 1
                elif dp[i + 1][j] >= dp[i][j + 1]:
                    i += 1
                else:
                    j += 1

        # Lines kept as context: the lines around each change, and the headers of the blocks it is in
        keep_a = self._fold_context(la, ({i for i in range(len(la))} - {p[0] for p in pairs}) | {l - ra[0] for l in cause_a})
        keep_b = self._fold_context(lb, {j for j in range(len(lb))} - {p[1] for p in pairs})
        keep_a |= {line - ra[0] for line in ends_a}
        keep_b |= {line - rb[0] for line in ends_b}
        pairs = [p for p in pairs if p[0] not in keep_a and p[1] not in keep_b]

        # Runs of at least two consecutive unchanged lines are folded
        folds = []  # [(first line in src, first line in dst, length)]
        k = 0
        while k < len(pairs):
            end = k
            while end + 1 < len(pairs) and pairs[end + 1] == (pairs[end][0] + 1, pairs[end][1] + 1):
                end += 1
            if end - k + 1 >= 2:
                folds.append((ra[0] + pairs[k][0], rb[0] + pairs[k][1], end - k + 1))
            k = end + 1

        compact_src, compact_dst = src, dst
        actions = []
        if folds:
            # A fold is named after the lines it stands for: when the expansion of a step is merged with the
            # compaction of the next one, a fold of the same lines stays, and a fold of other lines is a new one
            # (instead of the "// ..." of one block moving to another block)
            owners = []
            for first, _, count in folds:
                ident = tuple(self._line_sig(i) for i in self.frame_lines[src][first:first + count])
                if ident not in self._fold_ids:
                    self._fold_count += 1
                    self._fold_ids[ident] = "fold#%d" % self._fold_count
                owners.append(self._fold_ids[ident])
            compact_src = self._folded_frame(src, [(f[0], f[2], o) for f, o in zip(folds, owners)])
            compact_dst = self._folded_frame(dst, [(f[1], f[2], o) for f, o in zip(folds, owners)])
            changed_a, changed_b = self._changes(compact_src, compact_dst)
            ra, rb = self._range(changed_a), self._range(changed_b)

        middle = dict(step, **{"from": compact_src, "to": compact_dst})
        middle.pop("_actions", None)
        # The focused lines may all have been folded away (only their unchanged lines were focused)
        span = max([r[1] - r[0] + 1 for r in (ra, rb) if r is not None] + [1])
        zoom = 1.0
        if span > visible:
            zoom = math.floor(visible / (span + 1) * 20) / 20
            if step.get("wide") and zoom < WIDE_MIN_ZOOM:
                zoom = 1.0  # it wouldn't fit anyway: rather scroll through it at a readable size
            zoom = max(MIN_ZOOM, MIN_ZOOM_FONT_SIZE / self.base_font_size, zoom)
            if zoom >= 0.95:
                zoom = 1.0

        if folds:
            actions.append(("step", {"from": src, "to": compact_src, "style": "fold", "focus": list(focus), "no_lineage": True,
                                     "label": self._first_label(step)}))
        if zoom < 1:
            actions.append(("zoom", zoom))
        actions.append(("step", middle))
        if zoom < 1:
            actions.append(("zoom", 1.0))
        if folds:
            actions.append(("step", {"from": compact_dst, "to": dst, "style": "fold", "focus": list(focus), "no_lineage": True}))
        return actions

    def _arrow_ends(self, step, index, lines):
        """The lines of a frame at the other end of the arrows that start or end on the given lines, if the step shows
        arrows."""
        event = self.scene_data["events"][step["_event"]] if "_event" in step else None
        if event is None or event.get("phase") not in ARROW_PHASES:
            return set()
        lines = set(lines)
        ends = set()
        for _, source, target, *_ in self._frame_edges(index):
            if source in lines or target in lines:
                ends.update((source, target))
        return ends - lines

    def _indent(self, line_id):
        runs, inlays, _ = self._line_layout(line_id)
        return min([r[0] for r in runs] + [i[0] for i in inlays], default=None)

    def _fold_context(self, lines, changed):
        """The lines (indices into lines) that are kept around the changed ones when folding: FOLD_CONTEXT lines on
        each side, and the headers of the blocks the change is in (the lines before it with less indentation), so that
        it is clear where the change is, and what it affects."""
        keep = set()
        for i in changed:
            keep.update(range(max(0, i - FOLD_CONTEXT), min(len(lines), i + FOLD_CONTEXT + 1)))
        # The header of each line: the nearest line before it with less indentation
        header, stack = [None] * len(lines), []
        for i, line_id in enumerate(lines):
            indent = self._indent(line_id)
            if indent is None:
                header[i] = stack[-1][1] if stack else None
                continue
            while stack and stack[-1][0] >= indent:
                stack.pop()
            header[i] = stack[-1][1] if stack else None
            stack.append((indent, i))
        for i in changed:
            j = header[i]
            for _ in range(FOLD_HEADERS):
                if j is None:
                    break
                keep.add(j)
                j = header[j]
        return keep

    def _folded_frame(self, index, folds):
        """A copy of a frame with the given runs of lines [(first line, count, owner)] replaced by fold lines."""
        lines = self.frame_lines[index]
        starts = {first: (count, owner) for first, count, owner in folds}
        result = []
        line = 0
        while line < len(lines):
            if line in starts:
                count, owner = starts[line]
                cols = [r[0] for lid in lines[line:line + count] for r in self.line_table[lid][0][:1]]
                self.line_table.append([[[min(cols) if cols else 0, FOLD_TEXT, owner, 0]], []])
                self._fold_members[len(self.line_table) - 1] = tuple(lines[line:line + count])
                result.append(len(self.line_table) - 1)
                line += count
            else:
                result.append(lines[line])
                line += 1
        self.frame_lines.append(result)
        if index in self.frame_memory:
            self.frame_memory[len(self.frame_lines) - 1] = self.frame_memory[index]
        return len(self.frame_lines) - 1

    @staticmethod
    def _zoom_reference(actions, i):
        """The step that a zoom action picks its scroll for: the next step, or the previous one at the end."""
        return actions[i + 1][1] if i + 1 < len(actions) else actions[i - 1][1]

    def _set_zoom(self, zoom, next_step):
        """Changes the zoom factor, and picks the scroll for the next step (keeping the same top line if possible)."""
        top_line = self.scroll / self.line_height
        self.zoom = zoom
        self.font_size = round(self.base_font_size * zoom, 3)
        self.cell = self._cell_at(self.font_size)
        self.line_height = self.base_line_height * self.font_size / self.base_font_size
        self.scroll = top_line * self.line_height
        self.scroll, self.hscroll = self._scroll_for(next_step)

    def _zoom_to(self, zoom, next_step):
        if abs(zoom - self.zoom) < 1e-9:
            return
        old = self.current
        self._set_zoom(zoom, next_step)
        new = self.build_frame(old.index)
        anims = []
        for line, (_, mob) in new.line_mobs.items():
            entry = old.line_mobs.get(line)
            anims.append(ReplacementTransform(entry[1], mob) if entry is not None else FadeIn(mob))
        anims += [FadeOut(mob) for line, (_, mob) in old.line_mobs.items() if line not in new.line_mobs]
        for key, mob in new.inlay_mobs.items():
            o = old.inlay_mobs.get(key)
            anims.append(ReplacementTransform(o, mob) if o is not None else FadeIn(mob))
        anims += [FadeOut(mob) for key, mob in old.inlay_mobs.items() if key not in new.inlay_mobs]
        for key, (_, mob) in new.arrow_mobs.items():
            o = old.arrow_mobs.get(key)
            anims.append(ReplacementTransform(o[1], mob) if o is not None else FadeIn(mob))
        anims += [FadeOut(mob) for key, (_, mob) in old.arrow_mobs.items() if key not in new.arrow_mobs]
        if anims:
            self.play(*anims, run_time=ZOOM_TIME)
        self.remove(*old.all())
        self.add(*new.all())
        self.current = new

    def _fade_marks(self):
        """Animations fading out the highlights of the last "mark" steps (during the step that follows them)."""
        anims = [FadeOut(m) for m in self._marks]
        self._marks = []
        return anims

    def _clear_marks(self):
        if self._marks:
            self.play(*self._fade_marks(), run_time=0.25)

    def _mark_scroll(self, step):
        """The scroll for a "mark" step: None (stay) if some of its nodes are in view."""
        lines = self._lines_with_owners(step["from"], set(step.get("focus", [])))
        if lines & self._visible_lines(step["from"], self.scroll):
            return None
        return self._scroll_for(step)

    def _play_mark(self, step):
        """Points out the focused nodes of the current frame: a highlight around them on each of their lines, kept
        until the next step."""
        focus = set(step.get("focus", []))
        color = MARK_COLORS.get(step.get("mark"), FOCUS_COLOR)
        index = self.current.index
        target = self._mark_scroll(step)
        if target is not None:
            self._clear_marks()
            self._scroll_to(target, self._visible_lines(index, target[0]))
        in_view = self._visible_lines(index, self.scroll)
        runs_by_line, inlays_by_line, _ = self._lines_of(index)
        rects = []
        for line in sorted(in_view & self._lines_with_owners(index, focus)):
            x0, top, _, cell, line_height = self._geometry(line)
            boxes = [(x0 + vcol * cell, x0 + (vcol + len(text)) * cell)
                     for _, vcol, text, owner, _ in runs_by_line.get(line, []) if owner in focus and text.strip()]
            for inlay in inlays_by_line.get(line, []):
                if inlay[4] in focus:
                    x, _, w, _ = self._inlay_box(inlay[0], inlay[1], inlay[3])
                    boxes.append((x - w / 2, x + w / 2))
            if not boxes:
                continue
            left, right = min(b[0] for b in boxes) - 0.05, max(b[1] for b in boxes) + 0.05
            rect = RoundedRectangle(corner_radius=0.05, width=right - left, height=line_height * 0.96,
                                    stroke_width=2, stroke_color=color)
            rect.set_fill(color, opacity=0.15)
            rect.move_to([(left + right) / 2, top - line_height / 2, 0])
            _z(rect, 1)
            rects.append(rect)
        if rects:
            self.play(LaggedStart(*[Create(r) for r in rects], lag_ratio=min(0.15, 1.0 / len(rects))),
                      run_time=MARK_TIME * self.pace)
            self._marks += rects
        else:
            self.wait(MARK_TIME * self.pace)
        self.wait(MARK_HOLD * self.pace)

    def _play_causes(self, step):
        """Points out what a transformation is based on (the step's causes, in the current frame), with an explanation
        in place of the step label. The highlights fade out during the transformation."""
        index = self.current.index
        in_view = self._visible_lines(index, self.scroll)
        runs_by_line, inlays_by_line, _ = self._lines_of(index)
        for cause in step["causes"]:
            owners, inlays = self._cause_targets([cause])
            color = MARK_COLORS.get(cause.get("kind"), FOCUS_COLOR)
            rects = []
            for line in sorted(in_view & self._cause_lines(index, [cause])):
                x0, top, _, cell, line_height = self._geometry(line)
                boxes = [(x0 + vcol * cell, x0 + (vcol + len(text)) * cell)
                         for _, vcol, text, owner, _ in runs_by_line.get(line, []) if owner in owners and text.strip()]
                for inlay in inlays_by_line.get(line, []):
                    if inlay[4] in owners or (inlay[4], inlay[3]) in inlays:
                        x, _, w, _ = self._inlay_box(inlay[0], inlay[1], inlay[3])
                        boxes.append((x - w / 2, x + w / 2))
                # Boxes next to each other are highlighted together
                merged = []
                for left, right in sorted(boxes):
                    if merged and left - merged[-1][1] < cell * 1.5:
                        merged[-1] = (merged[-1][0], max(merged[-1][1], right))
                    else:
                        merged.append((left, right))
                for left, right in merged:
                    rect = RoundedRectangle(corner_radius=0.05, width=right - left + 0.1, height=line_height * 0.96,
                                            stroke_width=2.5, stroke_color=color)
                    rect.set_fill(color, opacity=0.18)
                    rect.move_to([(left + right) / 2, top - line_height / 2, 0])
                    _z(rect, 1)
                    rects.append(rect)
            # The arrows of the edges it points at
            for key, (_, arrow) in self.current.arrow_mobs.items():
                if (key[0], key[1]) in inlays:
                    highlight = arrow.copy().set_color(color)
                    highlight[0].set_stroke(color, width=arrow[0].get_stroke_width() * 2.2, opacity=1)
                    highlight[1].set_fill(color, opacity=1)
                    _z(highlight, 1)
                    rects.append(highlight)
            if not rects:
                continue
            self._show_label(cause["label"])
            self.play(LaggedStart(*[Create(r) for r in rects], lag_ratio=min(0.15, 1.0 / len(rects))),
                      run_time=CAUSE_TIME * self.pace)
            self.wait(CAUSE_HOLD * self.pace)
            self._marks += rects
        self._show_label(step.get("label"))

    def _panel_anims(self, step):
        """Animations of the memory panel background between the current frame and the next. Returns (anims, panel of
        the next frame, mobjects to clean up)."""
        old = self.current.panel
        new = self._panel(step["to"], old)
        if new is old:
            return [], new, []
        if old is None:
            return [FadeIn(new[1])], new, []
        if new is None:
            return [FadeOut(old[1])], None, [old[1]]
        return [ReplacementTransform(old[1], new[1])], new, [old[1]]

    @staticmethod
    def _raise_movers(moves, copies):
        """Draws tokens moving into or out of the memory panel above the panel's background."""
        for o, n, *_ in list(moves) + list(copies):
            z = max(getattr(o, "z_index", 0), getattr(n, "z_index", 0))
            if z:
                _z(o, z)
                _z(n, z)

    def _play_generic(self, step, new_lines, run_time, highlight, arc=False, pulse_inlays=False, highlight_time=HIGHLIGHT_TIME):
        focus = set(step.get("focus", []))
        plan = self._plan(step, new_lines)
        rect = self._highlight(step, highlight_time) if highlight else None
        moves, copies, removed, added, static_pieces = self._split(plan, focus, arc)
        self._raise_movers(moves, copies)

        if arc:
            # Emphasize what is about to move
            moving = [o for o, n, on_arc in moves if on_arc]
            if moving:
                indicate_time = 0.2 if step.get("fast") else 0.35
                self.play(*[Indicate(m, color=FOCUS_COLOR, scale_factor=1.08) for m in moving], run_time=indicate_time)

        inlay_anims, inlay_final, inlay_pieces = self._inlay_anims(plan, pulse_inlays, focus if arc else ())
        panel_anims, panel, panel_pieces = self._panel_anims(step)
        # All the pieces of a node moving on an arc (and its inlays) take the same path, so they stay together
        centers = plan["arc_centers"]
        anims = [ReplacementTransform(o, n, path_func=_follow_path(*centers[on_arc], -PI / 3)) if on_arc else ReplacementTransform(o, n)
                 for o, n, on_arc in moves]
        anims += [TransformFromCopy(o, n) for o, n in copies]
        anims += [FadeOut(m, shift=DOWN * 0.1) for m in removed]
        anims += [FadeIn(m, shift=UP * 0.1) for m in added]
        arrow_anims, arrows = self._arrow_anims(step["to"])
        anims += inlay_anims + panel_anims + arrow_anims + self._fade_marks()
        if rect is not None:
            anims.append(FadeOut(rect))
        if anims:
            self.play(*anims, run_time=run_time)
        late_pieces = self._play_late(plan, inlay_final, run_time)

        pieces = [o for o, _, _ in moves] + [n for _, n, _ in moves] + [n for _, n in copies] + removed + added + inlay_pieces + panel_pieces + late_pieces
        self._finish(step, new_lines, static_pieces, {"pieces": pieces, "inlays": inlay_final, "panel": panel, "arrows": arrows})

    def _play_late(self, plan, inlay_final, run_time):
        """The second part of a step: copies of what the first part produced (e.g. the result of an instruction
        pushed onto the stack, after the values it popped moved into it). Returns the pieces to clean up."""
        if not plan["late_copies"]:
            return []
        new_tokens = plan["new_tokens"]
        anims, pieces, centers = [], [], {}
        for source, key in plan["late_copies"]:
            sl, sc, text = new_tokens[source]
            nl, nc, _ = new_tokens[key]
            o, n = self._piece([(sc, text)], sl), self._piece([(nc, text)], nl)
            if o is not None and n is not None:
                self._raise_movers([(o, n)], [])
                anims.append(TransformFromCopy(o, n, path_arc=-PI / 4))
                pieces.append(n)
                centers.setdefault(key[0], (o.get_center(), n.get_center()))
        for source, inlay in plan["late_inlays"]:
            # Out of the inlay of the token it is copied from, on the same path as the token
            mob = self._inlay(*inlay[:4])
            source_mob = inlay_final.get(source) if source is not None else None
            if source_mob is None:
                anims.append(FadeIn(mob))
            elif inlay[4] in centers:
                anims.append(TransformFromCopy(source_mob, mob, path_func=_follow_path(*centers[inlay[4]], -PI / 4)))
            else:
                anims.append(TransformFromCopy(source_mob, mob, path_arc=-PI / 4))
            inlay_final[inlay] = mob
        if anims:
            self.play(*anims, run_time=max(0.4, run_time * 0.8))
        return pieces

    def _play_expr_build(self, step, new_lines, run_time, highlight=True):
        """Expression building: the instructions that go away morph into the expressions that appear, while values
        move between the code and the stack."""
        focus = set(step.get("focus", []))
        plan = self._plan(step, new_lines)
        rect = self._highlight(step) if highlight else None
        moves, copies, removed, added, static_pieces = self._split(plan, focus, False)
        self._raise_movers(moves, copies)
        # Inlays that appear with the new tokens of their line travel with them (handled below)
        added_lines = set(plan["added_lines"].values())
        travelling = [i for i in plan["inlay_added"] if i[0] in added_lines] if removed else []
        plan["inlay_added"] = [i for i in plan["inlay_added"] if i not in travelling]
        inlay_anims, inlay_final, inlay_pieces = self._inlay_anims(plan, False)
        panel_anims, panel, panel_pieces = self._panel_anims(step)

        anims = [ReplacementTransform(o, n) for o, n, _ in moves] + [TransformFromCopy(o, n) for o, n in copies]
        arrow_anims, arrows = self._arrow_anims(step["to"])
        anims += inlay_anims + panel_anims + arrow_anims + self._fade_marks()
        pieces = []
        if removed and added:
            # What was consumed cross-fades into what was produced. Each new line comes out of the nearest
            # instruction that goes away, its inlays with it, all on the same path.
            shifts = {}
            for m in added:
                line = plan["added_lines"][id(m)]
                if line not in shifts:
                    source = min(removed, key=lambda r: abs(r.get_center()[1] - m.get_center()[1]))
                    shifts[line] = (m.get_center() - source.get_center(), source)
            for m in added:
                anims.append(FadeIn(m, shift=shifts[plan["added_lines"][id(m)]][0]))
            for inlay in travelling:
                mob = self._inlay(*inlay[:4])
                anims.append(FadeIn(mob, shift=shifts[inlay[0]][0]))
                inlay_final[inlay] = mob
            targets = {}
            for line, (shift, source) in shifts.items():
                targets.setdefault(id(source), source.get_center() + shift)
            target_center = VGroup(*added).get_center()
            anims += [FadeOut(m, target_position=targets.get(id(m), target_center)) for m in removed]
        else:
            anims += [FadeOut(m, shift=UP * 0.15) for m in removed]
            anims += [FadeIn(m, shift=DOWN * 0.15) for m in added]
            for inlay in travelling:
                mob = self._inlay(*inlay[:4])
                anims.append(FadeIn(mob, shift=DOWN * 0.15))
                inlay_final[inlay] = mob
        if rect is not None:
            anims.append(FadeOut(rect))
        if anims:
            self.play(*anims, run_time=run_time)
        pieces += self._play_late(plan, inlay_final, run_time)

        pieces += [o for o, _, _ in moves] + [n for _, n, _ in moves] + [n for _, n in copies] + removed + added + inlay_pieces + panel_pieces
        self._finish(step, new_lines, static_pieces, {"pieces": pieces, "inlays": inlay_final, "panel": panel, "arrows": arrows})

    # -----------------------------------------------------------------------------------------------------------------
    # main
    # -----------------------------------------------------------------------------------------------------------------

    def _add_bands(self):
        """Opaque bands above and below the code area, so that code scrolled out of view doesn't overlap the titles."""
        top_height = CODE_TOP - 0.05
        top = Rectangle(width=config.frame_width + 1, height=top_height, stroke_width=0)
        top.set_fill(BACKGROUND_COLOR, opacity=1).to_edge(UP, buff=0)
        bottom_height = (self.code_top - self.visible_height) + config.frame_height / 2
        bottom = Rectangle(width=config.frame_width + 1, height=max(0.01, bottom_height), stroke_width=0)
        bottom.set_fill(BACKGROUND_COLOR, opacity=1).to_edge(DOWN, buff=0)
        _z(top, 10)
        _z(bottom, 10)
        self._add_overlay(top, bottom)

    # -----------------------------------------------------------------------------------------------------------------
    # chunked rendering
    #
    # Rendering is dominated by the Python side (building and matching glyph mobjects), which manim's
    # --from_animation_number doesn't skip. A scene can instead render only a range of events, set by the environment:
    #   VF_MANIM_EVENTS=<first>:<end>   events [first, end) (end may be omitted). Either bound may also be a step of a
    #                                   stage, as <event>.<step>, so that a long stage can be split between chunks.
    #   VF_MANIM_PROGRESS=<directory>   write progress, in estimated seconds of video, to <directory>/chunk-<n>.json
    #   VF_MANIM_CHUNK=<n>              the chunk number used in the progress file name
    # The state at the first event (frame, scroll, title, phase) is replayed without building any mobjects, so chunks
    # rendered in parallel concatenate into the same video as a full render.
    # -----------------------------------------------------------------------------------------------------------------

    @staticmethod
    def _phase_shown(event):
        """Whether a phase event changes the display, and so is shown with its own title."""
        return event.get("changed") and any(s.get("style") != "instant" for s in event["steps"])

    @staticmethod
    def _pause_before(event):
        return TITLE_SWAP_TIME + PAUSE_BEFORE + (INTRO_TIME if event.get("intro") else 0)

    def _step_duration(self, step):
        total = 0.0
        for action, value in self._actions(step):
            pace = value.get("pace", 1.0) if action == "step" else 1.0
            if action == "zoom":
                total += ZOOM_TIME
            elif value.get("style") == "fold":
                total += FOLD_TIME
            elif value.get("style") == "mark":
                total += (MARK_TIME + MARK_HOLD) * pace
            elif value.get("style") == "inlay_only":
                total += INLAY_STEP_TIME * pace
            elif value.get("style") == "expr_build" and value.get("fast"):
                total += INSTRUCTION_STEP_TIME * pace
            elif value.get("fast"):
                total += (FAST_HIGHLIGHT_TIME + FAST_STEP_TIME) * pace
            else:
                total += (HIGHLIGHT_TIME + STEP_TIME) * pace
            if action == "step" and value.get("causes") and value.get("style") != "fold":
                total += (CAUSE_TIME + CAUSE_HOLD) * pace * len(value["causes"])
            if action == "step" and value.get("_hold"):
                total += RESULT_HOLD * pace
        return total

    @staticmethod
    def _splittable(event):
        """Whether an event can be split between chunks (only stages that animate their steps)."""
        return event["type"] == "stage" and bool(event.get("changed"))

    def event_duration(self, event, lo=0, hi=None):
        """An estimate of the video duration of an event, or of its steps [lo, hi), in seconds."""
        kind = event["type"]
        if kind == "init":
            return TITLE_SWAP_TIME + 0.5 + PAUSE_AFTER + (INTRO_TIME if event.get("intro") else 0)
        all_steps = event["steps"]
        hi = len(all_steps) if hi is None else hi
        if kind == "phase":
            title = TITLE_SWAP_TIME + (INTRO_TIME if event.get("intro") else 0.2) if self._phase_shown(event) else 0
            return title + PHASE_TIME / 2 + PHASE_TIME * len([s for s in all_steps if s.get("style") != "instant"])
        if not event.get("changed"):
            return TITLE_SWAP_TIME + max(FLICK_HOLD, 1 / config.frame_rate)
        total = (self._pause_before(event) if lo == 0 else 0) + (PAUSE_AFTER if hi == len(all_steps) else 0)
        for step in all_steps[lo:hi]:
            if step.get("style") != "instant":
                total += self._step_duration(step)
        return total

    def _event_range(self):
        """The part of the scene to render: ((first event, first step), (end event, end step)). Rendering stops
        before the end step of the end event; an end step of 0 means before the whole end event."""
        events = self.scene_data["events"]

        def parse(text, default):
            if not text:
                return default
            event, _, step = text.partition(".")
            return int(event), int(step) if step else 0

        a, _, b = os.environ.get("VF_MANIM_EVENTS", "").partition(":")
        first = parse(a, (0, 0))
        end = parse(b, (len(events), 0))
        if first[1] and not self._splittable(events[first[0]]):
            first = (first[0], 0)
        if end[0] >= len(events):
            end = (len(events), 0)
        elif end[1] and not self._splittable(events[end[0]]):
            end = (end[0], 0)
        return first, end

    def _report_progress(self, done):
        directory = os.environ.get("VF_MANIM_PROGRESS")
        if not directory:
            return
        # Called after every step: rewriting the file more than about once a second is pointless
        now = time.time()
        if now - getattr(self, "_last_report", 0.0) < 1.0 and done < self._chunk_total:
            return
        self._last_report = now
        path = os.path.join(directory, "chunk-%s.json" % os.environ.get("VF_MANIM_CHUNK", os.getpid()))
        try:
            with open(path + ".tmp", "w") as f:
                json.dump({"scene": self.SCENE_NAME, "done": done, "total": self._chunk_total, "pid": os.getpid()}, f)
            os.replace(path + ".tmp", path)
        except OSError:
            pass

    def _fast_forward(self, events, steps=0):
        """Replays the state changes of events, and of the first `steps` steps of the event after them, without
        rendering. Returns (frame, title, detail, description, phase)."""
        frame, title, detail, description, phase = None, "", "", "", ""
        all_events = self.scene_data["events"]
        partial = [(event, len(event.get("steps", []))) for event in events]
        if steps:
            partial.append((all_events[len(events)], steps))
        for event, count in partial:
            kind = event["type"]
            phase = event.get("phase", phase)
            self.gutter, self.arrows_on = self._phase_layout(phase)
            if kind == "init":
                frame = event["frame"]
                title, detail, description = event["name"], event.get("detail", ""), event.get("description", "")
                continue
            if kind == "stage" or (kind == "phase" and self._phase_shown(event)):
                title, detail = event["name"], event.get("detail", "") if kind == "stage" else ""
                description = event.get("description", "") if event.get("changed") else ""
            for step in event["steps"][:count]:
                # Must match construct and play_step: only non-instant steps of changed events scroll and zoom
                if step.get("style") != "instant" and (kind == "phase" or event.get("changed")):
                    actions = self._actions(step)
                    for i, (action, value) in enumerate(actions):
                        if action == "zoom":
                            self._set_zoom(value, self._zoom_reference(actions, i))
                        elif value.get("style") == "mark":
                            target = self._mark_scroll(value)
                            if target is not None:
                                self.scroll, self.hscroll = target
                        else:
                            self.scroll, self.hscroll = self._scroll_for(value)
                frame = step["to"]
                # The last action may end on a compacted frame (merged with the first action of the next step)
                step_actions = [v for a, v in self._actions(step) if a == "step"] if step.get("style") != "instant" else []
                if step_actions:
                    frame = step_actions[-1]["to"]
        return frame, title, detail, description, phase

    def _resume(self, frame, title, detail, description, phase):
        """Shows the replayed state at the start of a chunk, without animation."""
        self.set_phase(phase, animate=False)
        self.stage_detail = detail
        self.stage_description = description
        self.title = self._title_mobjects(title, detail, description)
        self._add_overlay(self.title)
        self.current = self.build_frame(frame)
        self.add(*self.current.all())

    # -----------------------------------------------------------------------------------------------------------------
    # main
    # -----------------------------------------------------------------------------------------------------------------

    def construct(self):
        self._add_bands()
        header = Text(self.scene_data["title"], font=FONT, font_size=DETAIL_FONT_SIZE, color=DETAIL_COLOR)
        # Scaled before it is placed: scaling keeps the center, which would move it away from the corner
        if header.width > config.frame_width / 2:
            header.scale_to_fit_width(config.frame_width / 2)
        header.to_corner(DR, buff=0.2)
        _z(header, 20)
        self._add_overlay(header)

        events = self.scene_data["events"]
        (first, first_step), (end, end_step) = self._event_range()
        # The events to play, with the range of their steps
        parts = []
        for index in range(first, min(end + 1, len(events))):
            event = events[index]
            lo = first_step if index == first else 0
            hi = end_step if index == end else len(event.get("steps", []))
            if index == end and end_step == 0:
                break
            parts.append((event, lo, hi))
        self._chunk_total = sum(self.event_duration(e, lo, hi) for e, lo, hi in parts)
        done = 0.0
        self._report_progress(done)
        if first > 0 or first_step > 0:
            self._resume(*self._fast_forward(events[:first], first_step))

        for event, lo, hi in parts:
            kind = event["type"]
            if kind == "init":
                self.set_phase(event["phase"], animate=False)
                self.swap_title(event["name"], event.get("detail", ""), event.get("description", ""))
                self.current = self.build_frame(event["frame"])
                group = self.current.group()
                self.play(FadeIn(group), run_time=0.5)
                self.remove(group)
                self.add(*self.current.all())
                self.wait(PAUSE_AFTER + (INTRO_TIME if event.get("intro") else 0))
            elif kind == "phase":
                if self._phase_shown(event):
                    # The display changes: say why, under the phase's name
                    self.swap_title(event["name"], "", event.get("description", ""))
                    self.wait(INTRO_TIME if event.get("intro") else 0.2)
                self.set_phase(event["phase"])
                for step in event["steps"]:
                    self.play_step(step, run_time=PHASE_TIME)
            elif not event.get("changed"):
                self.swap_title(event["name"], event.get("detail", ""))
                if event.get("phase") and event["phase"] != self.phase_name:
                    self.set_phase(event["phase"], animate=False)
                for step in event["steps"]:
                    self.apply_instant(step)
                self.wait(max(FLICK_HOLD, 1 / config.frame_rate))
            else:
                # A stage may be split between chunks: the title and pauses belong to its first and last step
                # Progress is reported after every step, as a chunk may be a part of a single long stage
                event_start = done
                if lo == 0:
                    self.swap_title(event["name"], event.get("detail", ""), event.get("description", ""))
                    if event.get("phase") and event["phase"] != self.phase_name:
                        self.set_phase(event["phase"], animate=False)
                    self.wait(PAUSE_BEFORE + (INTRO_TIME if event.get("intro") else 0))
                    done += self._pause_before(event)
                for step in event["steps"][lo:hi]:
                    self.play_step(step)
                    if step.get("style") != "instant":
                        done += self._step_duration(step)
                        self._report_progress(done)
                if hi == len(event["steps"]):
                    self._clear_marks()
                    self.wait(PAUSE_AFTER)
                done = event_start
            done += self.event_duration(event, lo, hi)
            self._report_progress(done)

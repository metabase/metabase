// How the pieces of the semantic layer example build on each other, from raw tables to the people and AI agents that use them.
// docs/data-modeling/guide.md
//
// Blue: people and AI agents, what they use directly (the published table, the metric, and the glossary),
// and the lines that lead to them.
// Purple: what those are built from, and the lines between them.
import {
  CORNER_RADIUS,
  type Tile,
  chip,
  connect,
  left,
  render,
  right,
  tile,
  top,
} from "../../../bin/docs-diagram/lib";

type Point = readonly [x: number, y: number];

const USED = "main";
const BUILDING_BLOCK = "highlight";

// A point on a tile's left or right edge, `offset` px below its middle.
const leftAt = (t: Tile, offset: number): Point => [left(t)[0], t.y + offset];
const rightAt = (t: Tile, offset: number): Point => [right(t)[0], t.y + offset];

// Lines that leave or enter the same edge of a tile are this far apart.
const LANE = 16;

const raw = tile(90, 110, "table", "RAW TABLES", {
  sublabels: ["BILLING PAYMENTS", "CRM ACCOUNTS"],
  style: "quiet",
});

const transform = tile(210, 290, "code", "TRANSFORM", {
  sublabels: ["PAYMENTS"],
  style: BUILDING_BLOCK,
});
const published = tile(360, 290, "table", "PUBLISHED TABLE", {
  sublabels: ["PAYMENTS"],
  style: USED,
});
const glossary = tile(published.x, 110, "book", "GLOSSARY", {
  sublabels: ["BLUEBIRD, POD, PMR"],
  style: USED,
});
// People sit one lane above the main row, so the line from the published table runs straight in.
const people = tile(890, 290 - LANE, "person", "PEOPLE", {
  sublabels: ["AND AI AGENTS"],
  style: USED,
});

const segment = tile(570, 400, "filter", "SEGMENT", {
  sublabels: ["BUSINESS PLAN PAYMENTS"],
  style: BUILDING_BLOCK,
});
const measures = tile(570, 560, "sigma", "MEASURES", {
  sublabels: ["NET AMOUNT", "PAYING ACCOUNTS"],
  style: BUILDING_BLOCK,
});
const metric = tile(770, 480, "chart", "METRIC", {
  sublabels: ["REVENUE PER ACCOUNT"],
  style: USED,
});

// Where the lines turn. Each clears the labels next to it.
const TO_MEASURES_X = 450;
const TO_SEGMENT_X = 470;
// The segment and the measures turn at the same point, halfway to the metric.
const TO_METRIC_X = (right(segment)[0] + left(metric)[0]) / 2;
const METRIC_TO_PEOPLE_X = 826;

const parts = [
  raw,
  glossary,
  transform,
  published,
  people,
  segment,
  measures,
  metric,
  connect([right(raw), [transform.x, raw.y], top(transform)], {
    style: "quiet",
  }),
  connect([right(transform), left(published)], { style: BUILDING_BLOCK }),
  // The published table fans out: straight to people, and down to the segment and the measures.
  connect([rightAt(published, -LANE), left(people)], { style: USED }),
  connect(
    [
      right(published),
      [TO_SEGMENT_X, published.y],
      [TO_SEGMENT_X, segment.y],
      left(segment),
    ],
    { style: BUILDING_BLOCK },
  ),
  connect(
    [
      rightAt(published, LANE),
      [TO_MEASURES_X, published.y + LANE],
      [TO_MEASURES_X, measures.y],
      left(measures),
    ],
    { style: BUILDING_BLOCK },
  ),
  // The segment and the measures both feed the metric.
  connect(
    [
      right(segment),
      [TO_METRIC_X, segment.y],
      [TO_METRIC_X, metric.y - LANE],
      leftAt(metric, -LANE),
    ],
    { style: BUILDING_BLOCK },
  ),
  connect(
    [
      right(measures),
      [TO_METRIC_X, measures.y],
      [TO_METRIC_X, metric.y + LANE],
      leftAt(metric, LANE),
    ],
    { style: BUILDING_BLOCK },
  ),
  connect(
    [
      right(metric),
      [METRIC_TO_PEOPLE_X, metric.y],
      [METRIC_TO_PEOPLE_X, people.y + LANE],
      leftAt(people, LANE),
    ],
    { style: USED },
  ),
  connect([right(glossary), [people.x, glossary.y], top(people)], {
    style: USED,
  }),
  chip((right(raw)[0] + transform.x - CORNER_RADIUS) / 2, raw.y, "READS"),
  chip((right(transform)[0] + left(published)[0]) / 2, transform.y, "WRITES"),
];

const title = "FROM RAW TABLES TO PEOPLE AND AI AGENTS";

render({
  out: "docs/data-modeling/images/semantic-layer-dependencies.png",
  title,
  parts,
});

// A dark version, for pages with a dark background. No page uses it yet.
render({
  out: "docs/data-modeling/images/semantic-layer-dependencies-dark.png",
  title,
  parts,
  dark: true,
});

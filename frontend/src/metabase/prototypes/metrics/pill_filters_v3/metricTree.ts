import type { Resolver } from "../explorer_v3/dimensions";
import type { FormulaToken, MetricDraft, Op } from "../explorer_v3/formula";
import {
  type InvestigationNode,
  type InvestigationTree,
  breakoutsAround,
} from "../investigation/data";

type Format = InvestigationNode["format"];
type Values = { previous: number; current: number; format: Format };

/** Made-up monthly values for the sample measures: previous, current. */
const MEASURE_VALUES: Record<string, Values> = {
  Revenue: { previous: 1_276_000, current: 1_209_600, format: "currency" },
  Discounts: { previous: 54_000, current: 60_500, format: "currency" },
  Tax: { previous: 89_300, current: 84_900, format: "currency" },
  Orders: { previous: 20_000, current: 18_992, format: "count" },
  "New customers": { previous: 2_400, current: 2_150, format: "count" },
  "New accounts": { previous: 1_850, current: 1_790, format: "count" },
  Payments: { previous: 412_000, current: 398_500, format: "currency" },
};

const hashOf = (text: string) =>
  [...text].reduce((hash, char) => (hash * 31 + char.charCodeAt(0)) % 9973, 7);

function valuesOfMeasure(name: string): Values {
  const known = MEASURE_VALUES[name];
  if (known) {
    return known;
  }
  const previous = 1_000 + (hashOf(name) % 50) * 1_000;
  return {
    previous,
    current: previous * (1 + ((hashOf(name) % 13) - 7) / 100),
    format: "count",
  };
}

/** A filtered slice: a share of the whole, moving a little differently. */
function sliceOf(values: Values, filters: string[]): Values {
  if (filters.length === 0) {
    return values;
  }
  const key = filters.join(",");
  const share = 0.2 + (hashOf(key) % 30) / 100;
  const delta = (values.current - values.previous) / values.previous;
  const shift = ((hashOf(key) % 9) - 4) / 100;
  const previous = values.previous * share;
  return { ...values, previous, current: previous * (1 + delta + shift) };
}

const apply = (op: Op, a: number, b: number) => {
  switch (op) {
    case "+":
      return a + b;
    case "−":
      return a - b;
    case "×":
      return a * b;
    case "÷":
      return b === 0 ? 0 : a / b;
  }
};

/** Left to right, × and ÷ before + and −. Parentheses are ignored. */
function evaluate(values: number[], ops: Op[]): number {
  const terms = [values[0]];
  const sumOps: Op[] = [];
  ops.forEach((op, i) => {
    if (op === "×" || op === "÷") {
      terms[terms.length - 1] = apply(
        op,
        terms[terms.length - 1],
        values[i + 1],
      );
    } else {
      sumOps.push(op);
      terms.push(values[i + 1]);
    }
  });
  return sumOps.reduce(
    (total, op, i) => apply(op, total, terms[i + 1]),
    terms[0],
  );
}

function formatOf(children: Values[], ops: Op[]): Format {
  const divide = ops.indexOf("÷");
  if (divide >= 0) {
    const [top, bottom] = [children[divide], children[divide + 1]];
    if (top.format === bottom.format) {
      return "percent";
    }
    return top.format === "currency" ? "currency" : "count";
  }
  return children[0]?.format ?? "count";
}

type Options = {
  nameOf: (id: string) => string;
  segmentName: (id: string) => string;
  resolver: Resolver;
};

/** The draft's formula as a metric tree with made-up numbers. */
export function metricTreeOf(
  draft: MetricDraft,
  { nameOf, segmentName, resolver }: Options,
): InvestigationTree {
  const nodes: Record<string, InvestigationNode> = {};

  const visit = (
    id: string,
    name: string,
    formula: FormulaToken[],
    filters: string[],
  ): Values => {
    const terms = formula.filter(
      (token): token is FormulaToken & { kind: "term" } =>
        token.kind === "term",
    );
    const ops = formula.flatMap((token) =>
      token.kind === "op" ? [token.op] : [],
    );
    const children = terms.map((term, i) => {
      const childId = `${id}/${i}`;
      const termFilters = [...filters, ...term.filters];
      const label = term.filters.length
        ? `${nameOf(term.measureId)} (${term.filters.map(segmentName).join(", ")})`
        : nameOf(term.measureId);
      const inner = resolver.inner(term.measureId);
      if (inner) {
        return visit(childId, label, inner.formula, termFilters);
      }
      const values = sliceOf(
        valuesOfMeasure(nameOf(term.measureId)),
        termFilters,
      );
      nodes[childId] = node(childId, label, "measure", values);
      return values;
    });

    const values: Values =
      children.length === 1
        ? children[0]
        : {
            previous: evaluate(
              children.map((child) => child.previous),
              ops,
            ),
            current: evaluate(
              children.map((child) => child.current),
              ops,
            ),
            format: formatOf(children, ops),
          };
    nodes[id] = {
      ...node(id, name, "metric", values),
      combine: ops.some((op) => op === "×" || op === "÷") ? "product" : "sum",
      children: terms.map((_, i) => ({
        id: `${id}/${i}`,
        op: i === 0 ? null : ops[i - 1],
      })),
    };
    return values;
  };

  const where = draft.where.map(({ filter }) => filter);
  visit("root", draft.name || "New metric", draft.formula, where);
  return { nodes, rootId: "root" };
}

function node(
  id: string,
  name: string,
  kind: InvestigationNode["kind"],
  { previous, current, format }: Values,
): InvestigationNode {
  return {
    id,
    name,
    kind,
    format,
    previous,
    current,
    verdict: "",
    annotation: { kind: "none" },
    breakouts: breakoutsAround((current - previous) / previous),
  };
}

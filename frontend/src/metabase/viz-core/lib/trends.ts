import type {
  Insight,
  InsightExpression,
  InsightExpressionOperand,
  InsightExpressionOperator,
} from "metabase-types/api";

type ApplyOperator = (...args: number[]) => number;

// mappings of allowed operators
const EXPRESSION_OPERATORS = new Map<InsightExpressionOperator, ApplyOperator>([
  ["+", (...args) => args.reduce((x, y) => x + y)],
  ["-", (...args) => args.reduce((x, y) => x - y)],
  ["*", (...args) => args.reduce((x, y) => x * y)],
  ["/", (...args) => args.reduce((x, y) => x / y)],
  ["log", (x) => Math.log(x)],
  ["pow", (x, y) => Math.pow(x, y)],
  ["exp", (x) => Math.pow(Math.E, x)],
]);

// list of allowed expressions
const EXPRESSION_IDENTIFIERS = new Set(["x"]);

function computeExpression(
  node: InsightExpression | InsightExpressionOperand,
  x: number,
): number {
  if (Array.isArray(node)) {
    const [operator, ...args] = node;
    if (EXPRESSION_OPERATORS.has(operator)) {
      const operatorFn = EXPRESSION_OPERATORS.get(operator);
      const argValues = args.map((arg) => computeExpression(arg, x));
      if (operatorFn) {
        return operatorFn(...argValues);
      }
    }
  } else if (typeof node === "number") {
    return node;
  } else if (typeof node === "string" && EXPRESSION_IDENTIFIERS.has(node)) {
    return x;
  }
  throw new Error(`Invalid expression: ${node}`);
}

export const getTrendLineFunction = (insight: Insight): ApplyOperator => {
  const bestFit = insight["best-fit"];

  if (bestFit) {
    return (x) => computeExpression(bestFit, x);
  }

  return (x) => x * insight.slope + insight.offset;
};

type Scale = "linear" | "log";

type TrendFamily = {
  xScale: Scale;
  yScale: Scale;
  model: (offset: number, slope: number) => (x: number) => number;
};

// Matches backend `trendline-function-families` in `metabase.analyze.fingerprint.insights`.
const TRENDLINE_FUNCTION_FAMILIES: TrendFamily[] = [
  {
    xScale: "linear",
    yScale: "linear",
    model: (offset, slope) => (x) => offset + slope * x,
  },
  {
    xScale: "linear",
    yScale: "log",
    model: (offset, slope) => (x) => Math.exp(offset) * Math.exp(slope * x),
  },
  {
    xScale: "log",
    yScale: "linear",
    model: (offset, slope) => (x) => offset + slope * Math.log(x),
  },
  {
    xScale: "log",
    yScale: "log",
    model: (offset, slope) => (x) => Math.exp(offset) * Math.pow(x, slope),
  },
];

function simpleLinearRegression(
  points: [number, number][],
  xScale: Scale,
  yScale: Scale,
): [number, number] | null {
  let count = 0;
  let mx = 0;
  let my = 0;
  let ssx = 0;
  let ssxy = 0;

  for (const [rawX, rawY] of points) {
    if ((xScale === "log" && rawX <= 0) || (yScale === "log" && rawY <= 0)) {
      return null;
    }

    const x = xScale === "log" ? Math.log(rawX) : rawX;
    const y = yScale === "log" ? Math.log(rawY) : rawY;

    if (!Number.isFinite(x) || !Number.isFinite(y)) {
      return null;
    }

    count += 1;
    const nextMx = mx + (x - mx) / count;
    const nextMy = my + (y - my) / count;
    ssx += (x - nextMx) * (x - mx);
    ssxy += (x - nextMx) * (y - my);
    mx = nextMx;
    my = nextMy;
  }

  if (count < 2 || ssx === 0) {
    return null;
  }

  const slope = ssxy / ssx;
  const offset = my - mx * slope;

  if (!Number.isFinite(slope) || !Number.isFinite(offset)) {
    return null;
  }

  return [offset, slope];
}

export const fitTrendLineFunction = (
  points: [number, number][],
): ((x: number) => number) | null => {
  if (points.length < 2) {
    return null;
  }

  let bestModel: ((x: number) => number) | null = null;
  let bestMae = Infinity;

  for (const family of TRENDLINE_FUNCTION_FAMILIES) {
    const regression = simpleLinearRegression(
      points,
      family.xScale,
      family.yScale,
    );
    if (!regression) {
      continue;
    }

    const [offset, slope] = regression;
    const model = family.model(offset, slope);
    let absErrorSum = 0;
    let valid = true;

    for (const [x, y] of points) {
      const predicted = model(x);
      if (!Number.isFinite(predicted)) {
        valid = false;
        break;
      }
      absErrorSum += Math.abs(y - predicted);
    }

    if (!valid) {
      continue;
    }

    const mae = absErrorSum / points.length;
    if (Number.isFinite(mae) && mae < bestMae) {
      bestMae = mae;
      bestModel = model;
    }
  }

  return bestModel;
};

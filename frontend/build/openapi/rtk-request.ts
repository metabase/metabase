import ts from "typescript";

import {
  hasComputedName,
  member,
  unionMembers,
  unwrap,
} from "./typescript-utils";

export type UrlSlot =
  | { kind: "text"; text: string }
  | { kind: "span"; expression: ts.Expression }
  | { kind: "tag"; name: string };

export type TagSlot = Extract<UrlSlot, { kind: "tag" }>;

interface RequestUrl {
  path: string;
  pathSlots: UrlSlot[];
  query: UrlSlot[];
  tags: TagSlot[];
}

export interface RtkRequest {
  method: string;
  url: RequestUrl;
  params: ts.Expression | undefined;
  body: ts.Expression | undefined;
  headers: ts.Expression | undefined;
  extraOptions: ts.Expression | undefined;
  rawResponse: ts.Expression | undefined;
}

function expressionMember(object: ts.ObjectLiteralExpression, name: string) {
  const value = member(object, name);
  if (value && ts.isPropertyAssignment(value)) {
    return unwrap(value.initializer);
  }
  if (value && ts.isShorthandPropertyAssignment(value)) {
    return value.name;
  }
  return undefined;
}

export function mayOverride(
  { extraOptions }: RtkRequest,
  ...names: string[]
): boolean {
  return (
    extraOptions !== undefined &&
    (!ts.isObjectLiteralExpression(extraOptions) ||
      extraOptions.properties.some(
        (property) =>
          ts.isSpreadAssignment(property) || hasComputedName(property),
      ) ||
      names.some((name) => member(extraOptions, name) !== undefined))
  );
}

/** baseQuery spreads extraOptions last, so they can override the query's response mode. */
export function mayReturnRawResponse(
  checker: ts.TypeChecker,
  request: RtkRequest,
): boolean {
  let flag = request.rawResponse;
  const options = request.extraOptions;
  if (options) {
    if (!ts.isObjectLiteralExpression(options) || mayOverride(request)) {
      return true;
    }
    if (member(options, "rawResponse")) {
      flag = expressionMember(options, "rawResponse");
      if (!flag) {
        return true;
      }
    }
  }
  if (!flag) {
    return false;
  }
  return unionMembers(checker, checker.getTypeAtLocation(flag)).some(
    (type) =>
      !(
        type.flags &
        (ts.TypeFlags.Null | ts.TypeFlags.Undefined | ts.TypeFlags.Never)
      ) &&
      (type.flags & ts.TypeFlags.Any ||
        !checker.isTypeAssignableTo(type, checker.getFalseType())),
  );
}

function returnExpression(fn: ts.Node): ts.Expression | undefined {
  if (
    !ts.isArrowFunction(fn) &&
    !ts.isFunctionExpression(fn) &&
    !ts.isMethodDeclaration(fn)
  ) {
    return undefined;
  }
  if (!fn.body) {
    return undefined;
  }
  if (!ts.isBlock(fn.body)) {
    return unwrap(fn.body);
  }
  const returns: ts.ReturnStatement[] = [];
  const visit = (node: ts.Node) => {
    if (ts.isFunctionLike(node)) {
      return;
    }
    if (ts.isReturnStatement(node)) {
      returns.push(node);
    }
    ts.forEachChild(node, visit);
  };
  visit(fn.body);
  // A single return inside an if/loop can still fall through without a request.
  const last = fn.body.statements.at(-1);
  const value =
    returns.length === 1 && last && ts.isReturnStatement(last)
      ? last.expression
      : undefined;
  return value && unwrap(value);
}

function textSlots(text: string): UrlSlot[] {
  const slots: UrlSlot[] = [];
  let last = 0;
  for (const match of text.matchAll(/:\w+/g)) {
    slots.push({ kind: "text", text: text.slice(last, match.index) });
    slots.push({ kind: "tag", name: match[0].slice(1) });
    last = match.index + match[0].length;
  }
  slots.push({ kind: "text", text: text.slice(last) });
  return slots;
}

function splitAtQuery(slots: UrlSlot[]): {
  path: UrlSlot[];
  query: UrlSlot[];
} {
  const index = slots.findIndex(
    (slot) => slot.kind === "text" && slot.text.includes("?"),
  );
  const at = slots[index];
  if (index === -1 || !at || at.kind !== "text") {
    return { path: slots, query: [] };
  }
  const split = at.text.indexOf("?");
  return {
    path: [
      ...slots.slice(0, index),
      { kind: "text", text: at.text.slice(0, split) },
    ],
    query: [
      { kind: "text", text: at.text.slice(split + 1) },
      ...slots.slice(index + 1),
    ],
  };
}

function urlTemplate(url: ts.Expression): RequestUrl | undefined {
  if (
    !ts.isStringLiteral(url) &&
    !ts.isNoSubstitutionTemplateLiteral(url) &&
    !ts.isTemplateExpression(url)
  ) {
    return undefined;
  }
  const slots = ts.isTemplateExpression(url)
    ? [
        ...textSlots(url.head.text),
        ...url.templateSpans.flatMap((span): UrlSlot[] => [
          { kind: "span", expression: unwrap(span.expression) },
          ...textSlots(span.literal.text),
        ]),
      ]
    : textSlots(url.text);
  const { path, query } = splitAtQuery(slots);
  return {
    path: path
      .map((slot) => (slot.kind === "text" ? slot.text : "{param}"))
      .join(""),
    pathSlots: path,
    query,
    tags: slots.filter((slot): slot is TagSlot => slot.kind === "tag"),
  };
}

function isUnsupportedRequestProperty(
  property: ts.ObjectLiteralElementLike,
): boolean {
  return (
    hasComputedName(property) ||
    !(
      ts.isPropertyAssignment(property) ||
      ts.isShorthandPropertyAssignment(property)
    )
  );
}

/**
 * The request an RTK `query` function returns, when it is one statically known object or URL.
 */
export function resolveRtkRequest(
  config: ts.ObjectLiteralExpression,
): RtkRequest | undefined {
  const query = member(config, "query");
  const returned =
    query &&
    returnExpression(
      ts.isPropertyAssignment(query) ? unwrap(query.initializer) : query,
    );
  return returned && requestFromArgs(config, returned);
}

/** The request that `baseQuery` arguments describe, when they are one static object or URL. */
export function requestFromArgs(
  config: ts.ObjectLiteralExpression,
  args: ts.Expression,
): RtkRequest | undefined {
  const object = ts.isObjectLiteralExpression(args) ? args : undefined;
  const urlExpression = object ? expressionMember(object, "url") : args;
  const url = urlExpression && urlTemplate(urlExpression);
  const method = object && expressionMember(object, "method");
  if (
    !url ||
    (member(config, "extraOptions") &&
      !expressionMember(config, "extraOptions")) ||
    object?.properties.some(isUnsupportedRequestProperty) ||
    (method && !ts.isStringLiteral(method))
  ) {
    return undefined;
  }
  return {
    method: method?.text ?? "GET",
    url,
    params: object && expressionMember(object, "params"),
    body: object && expressionMember(object, "body"),
    headers: object && expressionMember(object, "headers"),
    extraOptions: expressionMember(config, "extraOptions"),
    rawResponse: object && expressionMember(object, "rawResponse"),
  };
}

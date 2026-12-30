import ts from "typescript";

import {
  type RtkRequest,
  type TagSlot,
  type UrlSlot,
  mayOverride,
} from "./rtk-request";
import {
  type Shape,
  type ShapeField,
  describeShape,
  typeShape,
  unionShape,
} from "./shape";
import {
  TypeWalkError,
  type WalkOptions,
  isStackOverflow,
} from "./type-comparison";
import {
  elementTypes,
  isObjectLike,
  properties,
  propertyName,
  symbolDeclaration,
  typeText,
  unionMembers,
  unwrap,
} from "./typescript-utils";
import {
  type JsonWalk,
  arrayLiteralShape,
  createJsonWalk,
  isAugmentedLibType,
  isGlobalValue,
  isLibDeclaration,
  isLibType,
  isPrototypeMember,
  jsonField,
  jsonView,
  literalType,
  numericUrlValue,
  propertyInitializer,
  resolveConst,
  stringShapes,
  unresolvedKeys,
} from "./value-conversion";

// `frontend/src/metabase/api/api.ts:22`
const RTK_CACHE_KEY = "__rtkCacheKey";
const REQUEST_FIELDS: readonly string[] = [
  "url",
  "method",
  "params",
  "body",
  "headers",
];

const NULLISH = ts.TypeFlags.Null | ts.TypeFlags.Undefined | ts.TypeFlags.Void;
const UNDEFINED = ts.TypeFlags.Undefined | ts.TypeFlags.Void;

export interface SentPart {
  variants: Shape[];
  notes: string[];
  unverified: string | undefined;
  /** The client sends this part whatever the value, even when what it holds is unverified. */
  alwaysSent: boolean;
}

interface SentPathParameter {
  source: string;
  encoded: boolean;
  values: Shape[];
  notes: string[];
  unverified: string | undefined;
}

export interface ClientRequest {
  kind: "modelled";
  method: string;
  path: string;
  pathParameters: SentPathParameter[];
  query: SentPart;
  body: SentPart;
}

export type ModelResult =
  | ClientRequest
  | { kind: "failed" | "unverified"; message: string };

type Payload = Extract<Shape, { kind: "type" | "object" }>;

interface ModelContext {
  checker: ts.TypeChecker;
  at: ts.Node;
}

export function modelClientRequest(
  checker: ts.TypeChecker,
  rtk: RtkRequest,
  at: ts.Node,
  options: WalkOptions = {},
): ModelResult {
  const context: ModelContext = { checker, at };
  const { method } = rtk;
  const foldsBody = method === "GET" && rtk.body !== undefined;

  const body = bodyPayloads(context, rtk.body, method);
  if (body.failure && !mayOverride(rtk, "body")) {
    return { kind: "failed", message: body.failure };
  }
  const params = paramsPayloads(context, rtk.params);
  const queryNotes = [...params.notes];
  const bodyNotes = [...body.notes];
  const paramsVariants = params.payloads.map((payload) =>
    withoutCacheKey(payload, "params", queryNotes),
  );
  const bodyVariants = body.payloads.map((payload) =>
    withoutCacheKey(payload, "body", bodyNotes),
  );
  const { pathSlots, query, tags } = rtk.url;
  const { parameters: tagParameters, unverified: tagUnverified } =
    substituteTags(
      context,
      tags,
      paramsVariants,
      bodyVariants.some((payload) => !isEmpty(payload)),
    );
  const unverified = extraOptionsUnverified(rtk) ?? tagUnverified;
  if (unverified) {
    return { kind: "unverified", message: unverified };
  }
  const parameters = pathParameters(context, pathSlots, tagParameters);

  const inline = inlineQuery(query);
  queryNotes.push(...inline.notes);
  if (inline.fields.length) {
    queryNotes.push(
      "the URL template's inline query string is kept by new URL (ApiClient.buildUrl)",
    );
  }
  // A GET body is sent as query parameters, so what stops the body being compared stops the query instead.
  let queryUnverified =
    inline.unverified ??
    params.unverified ??
    (foldsBody ? body.unverified : undefined);
  const onUnverified = (reason: string) => {
    queryUnverified ??= reason;
  };
  const inlinePayload: Payload = {
    kind: "object",
    fields: inline.fields,
    indexes: [],
    from: undefined,
  };

  const sources = [
    [inlinePayload],
    paramsVariants.map((payload) =>
      sendAsQuery(checker, payload, queryNotes, onUnverified),
    ),
  ];
  let sentBody: Shape[];
  if (foldsBody) {
    sources.push(
      bodyVariants.map((payload) =>
        sendAsQuery(checker, payload, queryNotes, onUnverified),
      ),
    );
    sentBody = [typeShape(checker.getUndefinedType())];
    queryNotes.push(
      ...bodyNotes.splice(0),
      "a GET body is sent as query parameters, so it is compared with the backend query (ApiClient._prepareRequest)",
    );
    bodyNotes.push(
      "a GET body is sent as query parameters, so no request body is sent (ApiClient._prepareRequest)",
    );
  } else {
    if (rtk.body && rtk.headers && hasUnverifiedMediaType(rtk.headers)) {
      body.unverified ??=
        "the request headers do not establish a JSON Content-Type";
    }
    const json = jsonBodyVariants(checker, bodyVariants, bodyNotes, options);
    sentBody = json.variants;
    body.unverified ??= json.unverified;
  }
  const queryVariants = queryPayloads(sources, onUnverified);

  return {
    kind: "modelled",
    method,
    path: rtk.url.path,
    pathParameters: parameters,
    query: {
      variants: queryVariants.map((payload) =>
        isEmpty(payload) ? typeShape(checker.getUndefinedType()) : payload,
      ),
      notes: [...new Set(queryNotes)],
      unverified: queryUnverified,
      // A query with no keys is always possible, so nothing about it is certain.
      alwaysSent: false,
    },
    body: {
      variants: sentBody,
      notes: [...new Set(bodyNotes)],
      unverified: foldsBody ? undefined : body.unverified,
      alwaysSent: !foldsBody && body.alwaysSent,
    },
  };
}

function jsonBodyVariants(
  checker: ts.TypeChecker,
  payloads: Payload[],
  notes: string[],
  options: WalkOptions,
): Pick<SentPart, "variants" | "unverified"> {
  const walk = createJsonWalk(options);
  try {
    return {
      variants: payloads.map((payload) =>
        sendAsJson(checker, payload, notes, walk),
      ),
      unverified: undefined,
    };
  } catch (error) {
    if (!(error instanceof TypeWalkError) && !isStackOverflow(error)) {
      throw error;
    }
    return {
      variants: [],
      unverified:
        error instanceof TypeWalkError
          ? error.message
          : "JSON modelling overflowed the call stack",
    };
  }
}

function plainType(value: Shape): ts.Type | undefined {
  return value.kind === "type" ? value.type : undefined;
}

function describeValues(checker: ts.TypeChecker, values: Shape[]): string {
  return describeShape(checker, unionShape(values));
}

function urlValue(
  checker: ts.TypeChecker,
  type: ts.Type,
  expression?: ts.Expression,
): Shape {
  const value = literalType(checker, type, expression);
  if (expression && value.flags & ts.TypeFlags.NumberLike) {
    return numericUrlValue(checker, expression, value) ?? typeShape(value);
  }
  return typeShape(value);
}

interface CopiedPayload {
  payload: Payload;
  notes: string[];
  unverified: string | undefined;
}

/**
 * The fields the client's spread copy of `type` has (ApiClient._resolveOptions).
 * An object literal has no keys beyond its fields, so a literal with no fields still yields a payload.
 * An object rest carries whatever keys the caller passed beyond the destructured ones,
 * so a rest with no declared properties cannot be compared.
 */
function typePayload(
  { checker, at }: ModelContext,
  type: ts.Type,
  expression: ts.Expression,
  channel: "params" | "body",
  asQuery: boolean,
): CopiedPayload {
  const exact = ts.isObjectLiteralExpression(expression);
  const unverified = (reason: string): CopiedPayload => ({
    payload: { kind: "type", type },
    notes: [],
    unverified: `the client copies ${channel} with { ...value } before sending it, and ${reason} (ApiClient._resolveOptions)`,
  });
  if (
    type.flags &
    (ts.TypeFlags.Any |
      ts.TypeFlags.Unknown |
      ts.TypeFlags.NonPrimitive |
      ts.TypeFlags.TypeParameter)
  ) {
    return unverified(
      `its own keys are known only at runtime, because it is ${typeText(checker, type)}`,
    );
  }
  // BaseQueryArgs types params as an object, null or void, so only a body reaches these.
  if (
    !isObjectLike(type) ||
    checker.isArrayType(type) ||
    checker.isTupleType(type)
  ) {
    return unverified(
      `the checker does not model the copy of a ${typeText(checker, type)}`,
    );
  }
  if (isAugmentedLibType(type)) {
    return unverified(
      "the checker does not model own properties of an augmented library type",
    );
  }
  if (!type.isIntersection() && isLibType(type)) {
    return unverified(
      `a ${typeText(checker, type)} keeps its data behind prototype accessors`,
    );
  }
  if (!asQuery && checker.getPropertyOfType(type, "toJSON")) {
    return unverified("a toJSON method may replace the whole body");
  }
  const own = properties(type).filter(
    (property) => !isPrototypeMember(property),
  );
  const dropped = properties(type).filter(
    (property) => !own.includes(property),
  );
  const indexes = checker.getIndexInfosOfType(type);
  const reason = unresolvedKeys(checker, expression);
  if (reason) {
    return unverified(reason);
  }
  if (!exact && !own.length && !indexes.length && !dropped.length) {
    return {
      payload: { kind: "type", type },
      notes: [],
      unverified: undefined,
    };
  }
  return {
    payload: {
      kind: "object",
      fields: own.map((property) => {
        const initializer = propertyInitializer(property, expression);
        const value = checker.getTypeOfSymbolAtLocation(property, at);
        return {
          name: property.name,
          shape: asQuery
            ? urlValue(checker, value, initializer)
            : typeShape(value),
          optional: (property.flags & ts.SymbolFlags.Optional) !== 0,
          declaration: symbolDeclaration(property),
          initializer,
        };
      }),
      indexes: indexes.map((index) => ({
        keyType: index.keyType,
        shape: typeShape(index.type),
        declaration: index.declaration,
      })),
      from: type,
    },
    notes: dropped.map(
      (property) =>
        `${property.name} is a method or accessor, which { ...value } and JSON.stringify both leave out (ApiClient._resolveOptions)`,
    ),
    unverified: undefined,
  };
}

function isEmpty(payload: Payload): boolean {
  return (
    (payload.kind === "type" &&
      (payload.type.flags & ts.TypeFlags.Undefined) !== 0) ||
    (payload.kind === "object" &&
      !payload.fields.length &&
      !payload.indexes.length)
  );
}

function paramsPayloads(
  context: ModelContext,
  expression: ts.Expression | undefined,
): { payloads: Payload[]; notes: string[]; unverified: string | undefined } {
  const { checker } = context;
  if (!expression) {
    return {
      payloads: [typeShape(checker.getUndefinedType())],
      notes: [],
      unverified: undefined,
    };
  }
  // TypeScript can merge both arms into one object type and lose the
  // initializer of a field such as count in flag ? {count: NaN} : {count: 2}.
  if (ts.isConditionalExpression(expression)) {
    const yes = paramsPayloads(context, unwrap(expression.whenTrue));
    const no = paramsPayloads(context, unwrap(expression.whenFalse));
    return {
      payloads: [...yes.payloads, ...no.payloads],
      notes: [...yes.notes, ...no.notes],
      unverified: yes.unverified ?? no.unverified,
    };
  }
  const type = checker.getTypeAtLocation(expression);
  const members = unionMembers(checker, type);
  const dropped = members.filter((member) => member.flags & NULLISH);
  const copied = members
    .filter((member) => !(member.flags & NULLISH))
    .map((member) => typePayload(context, member, expression, "params", true));
  const notes = [
    ...dropped.map(
      (member) =>
        `${typeText(checker, member)} in the frontend params sends no query parameters (baseQuery)`,
    ),
    ...copied.flatMap((entry) => entry.notes),
  ];
  return {
    payloads: [
      ...copied.map((entry) => entry.payload),
      ...(dropped.length ? [typeShape(checker.getUndefinedType())] : []),
    ],
    notes,
    unverified: copied.find((entry) => entry.unverified)?.unverified,
  };
}

function globalInterface(
  { checker }: ModelContext,
  name: string,
): ts.Type | undefined {
  const symbol = checker.resolveName(
    name,
    undefined,
    ts.SymbolFlags.Interface,
    false,
  );
  return symbol?.declarations?.some(isLibDeclaration)
    ? checker.getDeclaredTypeOfSymbol(symbol)
    : undefined;
}

function bodyPayloads(
  context: ModelContext,
  expression: ts.Expression | undefined,
  method: string,
): {
  payloads: Payload[];
  notes: string[];
  unverified: string | undefined;
  failure: string | undefined;
  alwaysSent: boolean;
} {
  const { checker } = context;
  const payloads: Payload[] = [];
  const notes: string[] = [];
  let unverified: string | undefined;
  let failure: string | undefined;
  if (!expression) {
    return {
      payloads: [typeShape(checker.getUndefinedType())],
      notes,
      unverified,
      failure,
      alwaysSent: false,
    };
  }
  const type = checker.getTypeAtLocation(expression);
  // A non-GET body is absent when the argument can be undefined.
  const constraint =
    checker.getBaseConstraintOfType(type) ??
    (type.flags & ts.TypeFlags.TypeParameter ? checker.getUnknownType() : type);
  const alwaysSent =
    method !== "GET" &&
    !checker.isTypeAssignableTo(checker.getUndefinedType(), constraint);
  const rawBodyTypes = ["FormData", "URLSearchParams"].flatMap((name) => {
    const rawType = globalInterface(context, name);
    return rawType ? [{ name, type: rawType }] : [];
  });
  for (const member of unionMembers(checker, type)) {
    const raw =
      !(member.flags & ts.TypeFlags.Any) &&
      rawBodyTypes.find((candidate) =>
        checker.isTypeAssignableTo(member, candidate.type),
      );
    if (member.flags & UNDEFINED) {
      payloads.push(typeShape(checker.getUndefinedType()));
    } else if (member.flags & ts.TypeFlags.Null) {
      if (method === "GET") {
        payloads.push(typeShape(checker.getUndefinedType()));
      } else {
        payloads.push({
          kind: "object",
          fields: [],
          indexes: [],
          from: undefined,
        });
        notes.push(
          "a null body is sent as the JSON object {} (ApiClient._resolveOptions and _prepareRequest)",
        );
      }
    } else if (raw) {
      // Structural compatibility cannot establish instanceof. In particular,
      // stripping a cache key copies own fields into a plain object.
      if (member !== raw.type) {
        payloads.push(typeShape(member));
        unverified = `the body is assignable to ${raw.name}, but its runtime prototype determines whether it is sent as a raw body (ApiClient._prepareRequest)`;
      } else if (method === "GET") {
        payloads.push(typeShape(checker.getUndefinedType()));
        notes.push(
          `a ${raw.name} body is not sent with a GET request (ApiClient._prepareRequest)`,
        );
      } else {
        payloads.push({ kind: "type", type: member });
        unverified = `a ${raw.name} body is sent as-is (ApiClient._prepareRequest), and its fields are appended at runtime`;
      }
    } else if (checker.isArrayType(member) || checker.isTupleType(member)) {
      failure =
        "the client throws before sending an array body (ApiClient._prepareRequest)";
    } else {
      const copied = typePayload(
        context,
        member,
        expression,
        "body",
        method === "GET",
      );
      payloads.push(copied.payload);
      notes.push(...copied.notes);
      unverified ??= copied.unverified;
    }
  }
  return { payloads, notes, unverified, failure, alwaysSent };
}

function withoutCacheKey(
  payload: Payload,
  channel: "params" | "body",
  notes: string[],
): Payload {
  if (
    payload.kind !== "object" ||
    !payload.fields.some((field) => field.name === RTK_CACHE_KEY)
  ) {
    return payload;
  }
  notes.push(
    `${RTK_CACHE_KEY} is removed from the ${channel} before sending (stripRtkCacheKey)`,
  );
  return {
    ...payload,
    fields: payload.fields.filter((field) => field.name !== RTK_CACHE_KEY),
  };
}

function withoutTypeFlags(
  checker: ts.TypeChecker,
  values: Shape[],
  removed: ts.TypeFlags,
): Shape[] {
  return values.flatMap((value): Shape[] => {
    const type = plainType(value);
    if (!type) {
      return [value];
    }
    const all = unionMembers(checker, type);
    const kept = all.filter((type) => !(type.flags & removed));
    if (kept.length === all.length) {
      return [value];
    }
    // `getNonNullableType` keeps a declared name such as `boolean` or `TaskRunType`,
    // but it also removes null, so it only fits when null is being removed or absent.
    const removesSameMembers = all.every(
      (type) =>
        !(type.flags & ts.TypeFlags.Void) &&
        (!(type.flags & ts.TypeFlags.Null) || removed & ts.TypeFlags.Null),
    );
    return removesSameMembers && kept.length
      ? [typeShape(checker.getNonNullableType(type))]
      : kept.map((member) => typeShape(member));
  });
}

function mayBeEmptyArray(checker: ts.TypeChecker, type: ts.Type): boolean {
  if (checker.isArrayType(type)) {
    return true;
  }
  if (
    !checker.isTupleType(type) ||
    !("target" in type) ||
    typeof type.target !== "object" ||
    type.target === null
  ) {
    return false;
  }
  return "minLength" in type.target && type.target.minLength === 0;
}

/**
 * The string conversion named by `reason` applied to each value named by `source`,
 * with a note keeping the value from before it.
 * With `items`, an array is sent one item at a time, each item through `String`.
 */
function stringifiedValues(
  checker: ts.TypeChecker,
  source: string,
  found: Shape[],
  reason: string,
  items: boolean,
) {
  let unverified: string | undefined;
  const convert = (type: ts.Type): Shape[] => {
    const shapes = stringShapes(checker, type);
    const gap = shapes.find((shape) => shape.kind === "unverified");
    if (gap) {
      unverified ??= `${source} (${typeText(checker, gap.from)}) is sent as text, and ${gap.reason} (${reason})`;
    }
    return shapes;
  };
  const values = found.flatMap((value): Shape[] => {
    const type = plainType(value);
    if (!type) {
      return [value];
    }
    const parts = unionMembers(checker, type);
    const results = parts.map((part): Shape => {
      if (items && (checker.isArrayType(part) || checker.isTupleType(part))) {
        const elements = elementTypes(checker, part).map((element) =>
          unionShape(convert(element)),
        );
        return elements.every((shape) => shape.kind === "type")
          ? typeShape(part)
          : {
              kind: "items",
              from: part,
              elements,
            };
      }
      return unionShape(convert(part));
    });
    return results.every((result, index) => plainType(result) === parts[index])
      ? [value]
      : results;
  });
  const before = describeValues(checker, found);
  const after = describeValues(checker, values);
  return {
    values,
    notes:
      before !== after
        ? [`${source} (${before}) is sent as ${after} (${reason})`]
        : [],
    unverified,
  };
}

function mapFields(
  payload: Payload,
  mapField: (field: ShapeField) => ShapeField | undefined,
  mapIndex: (shape: Shape) => Shape,
): Payload {
  if (payload.kind !== "object") {
    return payload;
  }
  const fields = payload.fields.flatMap((field) => {
    const mapped = mapField(field);
    return mapped ? [mapped] : [];
  });
  const indexes = payload.indexes.map((index) => ({
    ...index,
    shape: mapIndex(index.shape),
  }));
  return { ...payload, fields, indexes };
}

// `appendQueryParameters` skips a null or undefined value and appends an array item by item,
// so neither kind of value is guaranteed to put its key in the query string (appendQueryParameters).
function sendAsQuery(
  checker: ts.TypeChecker,
  payload: Payload,
  notes: string[],
  onUnverified: (reason: string) => void,
): Payload {
  return mapFields(
    payload,
    (field) => {
      const type = plainType(field.shape);
      if (!type) {
        return field;
      }
      const literal = arrayLiteralShape(type, field.initializer, (element) => {
        const sent = stringifiedValues(
          checker,
          field.name,
          [urlValue(checker, checker.getTypeAtLocation(element), element)],
          "appendQueryParameters",
          false,
        );
        if (sent.unverified) {
          onUnverified(sent.unverified);
        }
        return unionShape(sent.values);
      });
      if (literal) {
        return literal.elements.length
          ? { ...field, shape: literal }
          : undefined;
      }
      const types = unionMembers(checker, type);
      const kept = types.filter((type) => !(type.flags & NULLISH));
      if (
        kept.length &&
        kept.every(
          (part) =>
            checker.isTupleType(part) && !elementTypes(checker, part).length,
        )
      ) {
        return undefined;
      }
      const described = `${field.name} (${describeShape(checker, field.shape)})`;
      if (!kept.length) {
        notes.push(
          `${described} is null or undefined, so it is not sent (appendQueryParameters)`,
        );
        return undefined;
      }
      const hasNull = types.some((type) => type.flags & ts.TypeFlags.Null);
      const nullish = kept.length < types.length;
      const emptyArray = kept.some((type) => mayBeEmptyArray(checker, type));
      if (hasNull || (nullish && !field.optional)) {
        notes.push(
          `${described} is not sent when it is null or undefined (appendQueryParameters)`,
        );
      }
      if (emptyArray && !field.optional) {
        notes.push(
          `${described} is not sent when its array is empty (appendQueryParameters)`,
        );
      }
      const optional = field.optional || nullish || emptyArray;
      const present = withoutTypeFlags(checker, [field.shape], NULLISH);
      const sent = stringifiedValues(
        checker,
        field.name,
        present,
        "appendQueryParameters",
        true,
      );
      notes.push(...sent.notes);
      if (sent.unverified) {
        onUnverified(sent.unverified);
      }
      return { ...field, shape: unionShape(sent.values), optional };
    },
    (value) => {
      const type = plainType(value);
      const present = type
        ? unionMembers(checker, type)
            .filter((member) => !(member.flags & NULLISH))
            .map(typeShape)
        : [value];
      const sent = stringifiedValues(
        checker,
        "[key]",
        present,
        "appendQueryParameters",
        true,
      );
      notes.push(...sent.notes);
      if (sent.unverified) {
        onUnverified(sent.unverified);
      }
      return unionShape(sent.values);
    },
  );
}

function jsonValue(
  checker: ts.TypeChecker,
  value: Shape,
  notes: string[],
  walk: JsonWalk,
): Shape {
  const type = plainType(value);
  if (!type) {
    return value;
  }
  const view = jsonView(checker, type, walk);
  if (view.kind !== "type" || view.type !== type) {
    notes.push(
      "body fields are compared after JSON.stringify conversion (JSON.stringify)",
    );
  }
  return view;
}

// `JSON.stringify` leaves out a property whose value is undefined (JSON.stringify).
function sendAsJson(
  checker: ts.TypeChecker,
  payload: Payload,
  notes: string[],
  walk: JsonWalk,
): Payload {
  return mapFields(
    payload,
    (field) => {
      const described = `${field.name} (${describeShape(checker, field.shape)})`;
      const result = jsonField(checker, field, walk);
      if (!result) {
        notes.push(
          `${described} has no JSON value, so JSON.stringify leaves it out of the body (JSON.stringify)`,
        );
        return undefined;
      }
      if (result.omitsValues) {
        notes.push(
          `${described} is left out of the body when its value cannot be serialised (JSON.stringify)`,
        );
      }
      if (result.convertsValues) {
        notes.push(
          "body fields are compared after JSON.stringify conversion (JSON.stringify)",
        );
      }
      return result.field;
    },
    (value) => jsonValue(checker, value, notes, walk),
  );
}

function queryPayloads(
  sources: Payload[][],
  onUnverified: (reason: string) => void,
): Payload[] {
  const nonempty = sources.filter((variants) =>
    variants.some((payload) => !isEmpty(payload)),
  );
  if (nonempty.length > 1) {
    onUnverified(
      "query parameters come from more than one source, which the checker does not model (ApiClient._prepareRequest)",
    );
  }
  return nonempty[0] ?? sources[0] ?? [];
}

// Only a statically known JSON content type establishes that the backend will parse the body as JSON.
function hasUnverifiedMediaType(headers: ts.Expression): boolean {
  if (!ts.isObjectLiteralExpression(headers)) {
    return true;
  }
  return headers.properties.some((property) => {
    if (!property.name || ts.isComputedPropertyName(property.name)) {
      return true;
    }
    const name = propertyName(property.name);
    if (name?.toLowerCase() !== "content-type") {
      return false;
    }
    if (
      !ts.isPropertyAssignment(property) ||
      !ts.isStringLiteral(property.initializer)
    ) {
      return true;
    }
    return !/^application\/(?:[\w.+-]+\+)?json(?:\s*;|$)/.test(
      property.initializer.text,
    );
  });
}

function extraOptionsUnverified(rtk: RtkRequest): string | undefined {
  return mayOverride(rtk, ...REQUEST_FIELDS)
    ? "extraOptions is spread over the request after url, method, params and body (baseQuery)"
    : undefined;
}

function encodedArgument(
  checker: ts.TypeChecker,
  expression: ts.Expression,
): ts.Expression | undefined {
  const inner = resolveConst(checker, expression);
  if (!ts.isCallExpression(inner) || inner.arguments.length !== 1) {
    return undefined;
  }
  return isGlobalValue(
    checker,
    resolveConst(checker, inner.expression),
    "encodeURIComponent",
  )
    ? inner.arguments[0]
    : undefined;
}

function knownTexts(checker: ts.TypeChecker, values: Shape[]): string[] {
  return values.flatMap((value) => {
    if (value.kind === "text") {
      return [value.text];
    }
    const type = plainType(value);
    return type
      ? unionMembers(checker, type).flatMap((part) =>
          part.isStringLiteral() ? [part.value] : [],
        )
      : [];
  });
}

// Clout matches the raw path before decoding. URL parsing also strips tabs,
// newlines and trailing spaces or C0 controls before resolving dot segments.
export function rawPathChangesSegment(text: string): boolean {
  return (
    /[/\\?#,;\t\r\n]/.test(text) || text.charCodeAt(text.length - 1) <= 0x20
  );
}

export function unsafePathFragment(text: string): boolean {
  // substituteUrlTags runs after interpolation, so a span can introduce a new tag.
  return rawPathChangesSegment(text) || /%|:\w/.test(text);
}

export function pathTextChangesSegment(
  text: string,
  encoded: boolean,
): boolean {
  return (
    text === "." || text === ".." || (!encoded && unsafePathFragment(text))
  );
}

function pathTextUnverified(
  checker: ts.TypeChecker,
  source: string,
  values: Shape[],
  encoded: boolean,
): string | undefined {
  const text = knownTexts(checker, values).find((candidate) =>
    pathTextChangesSegment(candidate, encoded),
  );
  return text === undefined
    ? undefined
    : `${source} may be ${JSON.stringify(text)}, which may change the route during URL construction or matching`;
}

function substituteTag(
  checker: ts.TypeChecker,
  name: string,
  params: Payload,
  hasBody: boolean,
): Omit<SentPathParameter, "source" | "encoded"> & { params: Payload } {
  const field =
    params.kind === "object"
      ? params.fields.find((field) => field.name === name)
      : undefined;
  const values = field
    ? withoutTypeFlags(checker, [field.shape], UNDEFINED)
    : [];
  const mayBeMissing =
    !field ||
    field.optional ||
    (field.shape.kind === "type" &&
      unionMembers(checker, field.shape.type).some(
        (part) => (part.flags & UNDEFINED) !== 0,
      ));
  const unknownKeys =
    (params.kind === "type" && !isEmpty(params)) ||
    (params.kind === "object" &&
      !field &&
      params.indexes.some((index) =>
        checker.isTypeAssignableTo(
          checker.getStringLiteralType(name),
          index.keyType,
        ),
      ));
  if (unknownKeys || (mayBeMissing && hasBody)) {
    return {
      values: [],
      notes: [],
      unverified: `:${name} may be supplied by runtime keys or the body, which the checker does not model (substituteUrlTags)`,
      params,
    };
  }
  return {
    values: [
      ...values,
      ...(mayBeMissing ? [{ kind: "text", text: "" } as const] : []),
    ],
    notes: [
      `:${name} is filled from params.${name}, or becomes an empty string when it has no defined value (substituteUrlTags)`,
    ],
    unverified: undefined,
    params:
      params.kind === "object"
        ? {
            ...params,
            fields: params.fields.filter((field) => field.name !== name),
          }
        : params,
  };
}

// Tags are substituted in URL order, and each one can consume a key a later tag would read.
function substituteTags(
  { checker }: ModelContext,
  tags: TagSlot[],
  params: Payload[],
  hasBody: boolean,
): { parameters: SentPathParameter[]; unverified: string | undefined } {
  let unsupported: string | undefined;
  const parameters = tags.map((slot) => {
    const values: Shape[] = [];
    const notes: string[] = [];
    let unverified: string | undefined;
    for (const [index, payload] of params.entries()) {
      const substituted = substituteTag(checker, slot.name, payload, hasBody);
      values.push(...substituted.values);
      notes.push(...substituted.notes);
      unverified ??= substituted.unverified;
      unsupported ??= substituted.unverified;
      params[index] = substituted.params;
    }
    const sent = stringifiedValues(
      checker,
      `:${slot.name}`,
      values,
      "substituteUrlTags",
      false,
    );
    return {
      source: `:${slot.name}`,
      encoded: true,
      values: sent.values,
      notes: [...new Set([...notes, ...sent.notes])],
      unverified:
        unverified ??
        sent.unverified ??
        pathTextUnverified(checker, `:${slot.name}`, sent.values, true),
    };
  });
  return { parameters, unverified: unsupported };
}

// A template literal converts a span with `String`, and `encodeURIComponent` does the same to its argument.
function spanParameter(
  { checker }: ModelContext,
  expression: ts.Expression,
): SentPathParameter {
  const argument = encodedArgument(checker, expression);
  const source = `\${${unwrap(expression).getText()}}`;
  const value = argument ?? unwrap(expression);
  const conversion = argument ? "encodeURIComponent" : "the template literal";
  const { values, notes, unverified } = stringifiedValues(
    checker,
    source,
    [urlValue(checker, checker.getTypeAtLocation(value), value)],
    `${conversion} applies String`,
    false,
  );
  return {
    source: "template expression",
    encoded: argument !== undefined,
    values,
    notes,
    unverified:
      unverified ??
      pathTextUnverified(checker, source, values, argument !== undefined),
  };
}

function pathParameters(
  context: ModelContext,
  path: UrlSlot[],
  tags: SentPathParameter[],
): SentPathParameter[] {
  const remaining = [...tags];
  const parameters: SentPathParameter[] = [];
  for (const slot of path) {
    if (slot.kind === "text") {
      continue;
    }
    const parameter: SentPathParameter | undefined =
      slot.kind === "span"
        ? spanParameter(context, slot.expression)
        : remaining.shift();
    if (parameter) {
      parameters.push(parameter);
    }
  }
  return parameters;
}

function inlineQuery(query: UrlSlot[]): {
  fields: ShapeField[];
  notes: string[];
  unverified: string | undefined;
} {
  if (query.some((slot) => slot.kind !== "text")) {
    return {
      fields: [],
      notes: [],
      unverified:
        "the checker does not model a dynamic inline query string (ApiClient.buildUrl)",
    };
  }
  const text = query
    .map((slot) => (slot.kind === "text" ? slot.text : ""))
    .join("");
  // Parsing the query on its own strips a second "?" and keeps whitespace
  // that the client's URL parser removes.
  const { searchParams } = new URL(`/?${text}`, "https://example.org");
  const fields: ShapeField[] = [];
  const names = new Set<string>();
  for (const [name, value] of searchParams) {
    if (names.has(name)) {
      return {
        fields: [],
        notes: [],
        unverified: `${name} is repeated in the inline query string, and the checker does not model repeated keys`,
      };
    }
    names.add(name);
    fields.push({
      name,
      shape: { kind: "text", text: value },
      optional: false,
      declaration: undefined,
    });
  }
  return {
    fields,
    notes: text.includes("#")
      ? ["fetch does not send the URL fragment (ApiClient.buildUrl)"]
      : [],
    unverified: undefined,
  };
}

import ts from "typescript";

import { type RtkRequest, requestFromArgs } from "./rtk-request";
import { member, unwrap } from "./typescript-utils";

export interface RtkBatchRequest {
  request: RtkRequest;
  /** What each mapped item resolves to: the `data` of its response, unchanged. */
  itemResponse: ts.Expression;
}

/**
 * The request of a `queryFn` that maps each item of its argument to one awaited `baseQuery`
 * call with the item as the body, and resolves each item to that response's `data`.
 *
 * Any other shape stays unresolved, such as a second `baseQuery` use, a request that
 * only some items make, or a response that the item changes before it resolves.
 */
export function resolveRtkBatchRequest(
  checker: ts.TypeChecker,
  config: ts.ObjectLiteralExpression,
): RtkBatchRequest | undefined {
  const queryFn = member(config, "query")
    ? undefined
    : member(config, "queryFn");
  const fn =
    queryFn &&
    functionNode(
      ts.isPropertyAssignment(queryFn) ? unwrap(queryFn.initializer) : queryFn,
    );
  const [items, , , baseQuery] = fn ? fn.parameters : [];
  if (!fn?.body || !items || !baseQuery) {
    return undefined;
  }
  const uses = references(checker, fn.body, baseQuery.name);
  const call = uses.length === 1 ? uses[0].parent : undefined;
  const isSingleArgumentCall =
    call !== undefined &&
    ts.isCallExpression(call) &&
    call.expression === uses[0] &&
    call.arguments.length === 1;
  if (!isSingleArgumentCall) {
    return undefined;
  }
  const site = awaitedConstant(call);
  const mapper = site && itemMapper(checker, site.statement, items.name);
  const item = mapper?.parameters[0];
  const args = call.arguments[0];
  const request = args && requestFromArgs(config, unwrap(args));
  if (
    !site ||
    !mapper ||
    !item ||
    !request?.body ||
    !refersTo(checker, request.body, item.name)
  ) {
    return undefined;
  }
  const itemResponse = mappedResponse(checker, mapper, site);
  return itemResponse && { request, itemResponse };
}

type FunctionNode =
  | ts.ArrowFunction
  | ts.FunctionExpression
  | ts.MethodDeclaration;

function functionNode(node: ts.Node): FunctionNode | undefined {
  return ts.isArrowFunction(node) ||
    ts.isFunctionExpression(node) ||
    ts.isMethodDeclaration(node)
    ? node
    : undefined;
}

function symbolOf(checker: ts.TypeChecker, identifier: ts.Identifier) {
  return ts.isShorthandPropertyAssignment(identifier.parent) &&
    identifier.parent.name === identifier
    ? checker.getShorthandAssignmentValueSymbol(identifier.parent)
    : checker.getSymbolAtLocation(identifier);
}

function refersTo(
  checker: ts.TypeChecker,
  expression: ts.Expression,
  name: ts.BindingName,
): boolean {
  return (
    ts.isIdentifier(expression) &&
    ts.isIdentifier(name) &&
    symbolOf(checker, expression) === checker.getSymbolAtLocation(name)
  );
}

function references(
  checker: ts.TypeChecker,
  root: ts.Node,
  name: ts.BindingName,
): ts.Identifier[] {
  const symbol = ts.isIdentifier(name)
    ? checker.getSymbolAtLocation(name)
    : undefined;
  const found: ts.Identifier[] = [];
  const visit = (node: ts.Node) => {
    if (ts.isIdentifier(node) && symbol && symbolOf(checker, node) === symbol) {
      found.push(node);
    }
    ts.forEachChild(node, visit);
  };
  visit(root);
  return found;
}

interface AwaitedConstant {
  name: ts.Identifier;
  statement: ts.VariableStatement;
}

/** `const name = await call;` as a statement of its own. */
function awaitedConstant(call: ts.CallExpression): AwaitedConstant | undefined {
  const awaited = call.parent;
  const declaration = awaited.parent;
  const list = declaration?.parent;
  const statement = list?.parent;
  const isConstant =
    ts.isAwaitExpression(awaited) &&
    ts.isVariableDeclaration(declaration) &&
    declaration.initializer === awaited &&
    ts.isIdentifier(declaration.name) &&
    ts.isVariableDeclarationList(list) &&
    list.declarations.length === 1 &&
    (list.flags & ts.NodeFlags.Const) !== 0 &&
    ts.isVariableStatement(statement);
  return isConstant
    ? { name: declaration.name, statement: statement }
    : undefined;
}

/** The callback of `items.map(callback)` whose body makes the request before anything else can return. */
function itemMapper(
  checker: ts.TypeChecker,
  statement: ts.VariableStatement,
  items: ts.BindingName,
): ts.ArrowFunction | ts.FunctionExpression | undefined {
  const block = statement.parent;
  const mapper = block.parent;
  const call = mapper?.parent;
  if (
    !ts.isBlock(block) ||
    !(ts.isArrowFunction(mapper) || ts.isFunctionExpression(mapper)) ||
    mapper.body !== block ||
    !ts.isCallExpression(call) ||
    call.arguments.length !== 1 ||
    call.arguments[0] !== mapper ||
    !ts.isPropertyAccessExpression(call.expression) ||
    call.expression.name.text !== "map" ||
    !refersTo(checker, call.expression.expression, items)
  ) {
    return undefined;
  }
  const returnsEarlier = returnStatements(block).some(
    (statementReturn) => statementReturn.pos < statement.pos,
  );
  return returnsEarlier ? undefined : mapper;
}

function returnStatements(block: ts.Block): ts.ReturnStatement[] {
  const found: ts.ReturnStatement[] = [];
  const visit = (node: ts.Node) => {
    if (ts.isFunctionLike(node)) {
      return;
    }
    if (ts.isReturnStatement(node)) {
      found.push(node);
    }
    ts.forEachChild(node, visit);
  };
  block.statements.forEach(visit);
  return found;
}

function isRejection(expression: ts.Expression): boolean {
  const call = unwrap(expression);
  return (
    ts.isCallExpression(call) &&
    ts.isPropertyAccessExpression(call.expression) &&
    ts.isIdentifier(call.expression.expression) &&
    call.expression.expression.text === "Promise" &&
    call.expression.name.text === "reject"
  );
}

/**
 * The one value the mapper resolves to, when it is `response.data`, maybe with a type
 * assertion, in the last statement. Every other return must reject.
 */
function mappedResponse(
  checker: ts.TypeChecker,
  mapper: ts.ArrowFunction | ts.FunctionExpression,
  site: AwaitedConstant,
): ts.Expression | undefined {
  if (!ts.isBlock(mapper.body)) {
    return undefined;
  }
  const returns = returnStatements(mapper.body);
  const resolved = returns.filter(
    ({ expression }) => !expression || !isRejection(expression),
  );
  const [last] = resolved;
  const expression = last?.expression;
  const value = expression && unwrap(expression);
  const isResponseData =
    resolved.length === 1 &&
    last === mapper.body.statements.at(-1) &&
    value !== undefined &&
    ts.isPropertyAccessExpression(value) &&
    value.name.text === "data" &&
    refersTo(checker, value.expression, site.name);
  return isResponseData ? expression : undefined;
}

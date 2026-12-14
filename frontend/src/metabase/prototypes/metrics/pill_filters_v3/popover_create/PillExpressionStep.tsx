import cx from "classnames";
import { type ReactNode, useEffect, useMemo, useState } from "react";
import { useLatest } from "react-use";

import { skipToken, useGetDatabaseQuery } from "metabase/api";
import { getColumnIcon } from "metabase/common/utils/columns";
import { diagnoseAndCompile } from "metabase/querying/expressions";
import {
  ActionIcon,
  Icon,
  Loader,
  Menu,
  Popover,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import * as Lib from "metabase-lib";
import type { IconName } from "metabase-types/api";

import {
  type BarItem,
  DROPDOWN_WIDTH,
  SuggestionList,
  useSuggestionList,
} from "../../explorer_v3/TokenBar";
import { search } from "../../explorer_v3/formula";
import { SaveForm } from "../SaveForm";
import { useInlineMeasures } from "../inlineCreate";

import P from "./PillExpression.module.css";

/**
 * V7: once New measure's table is picked, its definition is typed right in
 * the draft pill, like the metric's bar.
 */
const SAVE_ERROR = "Couldn't save the measure.";

const FUNCTIONS = {
  count: { label: "Count", source: "Count" },
  sum: { label: "Sum", source: "Sum" },
  avg: { label: "Average", source: "Average" },
  min: { label: "Min", source: "Min" },
  max: { label: "Max", source: "Max" },
  distinct: { label: "Distinct", source: "Distinct" },
} as const;

type Fn = keyof typeof FUNCTIONS;

const isFn = (value: string): value is Fn => value in FUNCTIONS;

const OPS: Record<string, { label: string; source: string }> = {
  "+": { label: "+", source: "+" },
  "-": { label: "−", source: "-" },
  "*": { label: "×", source: "*" },
  "/": { label: "÷", source: "/" },
  "(": { label: "(", source: "(" },
  ")": { label: ")", source: ")" },
};

type Tok =
  | { kind: "agg"; key: string; fn: Fn; column: string | null }
  | { kind: "fn"; key: string; fn: Fn; inner: Tok[] }
  | { kind: "col"; key: string; column: string }
  | { kind: "op"; key: string; op: string }
  | { kind: "num"; key: string; value: string };

const NUMBER = /^\d+(\.\d+)?$/;

const BINARY_OPS = ["+", "-", "*", "/"];

const endsWithOperand = (level: Tok[]) => {
  const last = level[level.length - 1];
  return last != null && (last.kind !== "op" || last.op === ")");
};

/** Adds a value, with a + before it when it follows another value. */
const joined = (level: Tok[], ...added: Tok[]): Tok[] =>
  endsWithOperand(level)
    ? [...level, { kind: "op", key: newKey(), op: "+" }, ...added]
    : [...level, ...added];

const withOp = (tokens: Tok[], key: string, op: string): Tok[] =>
  tokens.map((token) => {
    if (token.key === key && token.kind === "op") {
      return { ...token, op };
    }
    if (token.kind === "fn") {
      return { ...token, inner: withOp(token.inner, key, op) };
    }
    return token;
  });

let nextKey = 0;
const newKey = () => `t${nextKey++}`;

const toSource = (tokens: Tok[]): string =>
  tokens
    .map((token) => {
      switch (token.kind) {
        case "agg":
          return token.column == null
            ? `${FUNCTIONS[token.fn].source}()`
            : `${FUNCTIONS[token.fn].source}([${token.column}])`;
        case "fn":
          return `${FUNCTIONS[token.fn].source}(${toSource(token.inner)})`;
        case "col":
          return `[${token.column}]`;
        case "op":
          return OPS[token.op].source;
        case "num":
          return token.value;
      }
    })
    .join(" ");

const labelOf = (token: Tok): string => {
  switch (token.kind) {
    case "agg":
      return token.column == null
        ? FUNCTIONS[token.fn].label
        : `${FUNCTIONS[token.fn].label} of ${token.column}`;
    case "fn":
      return `${FUNCTIONS[token.fn].label} of ${token.inner.map(labelOf).join(" ")}`;
    case "col":
      return token.column;
    case "op":
      return OPS[token.op].label;
    case "num":
      return token.value;
  }
};

/** Stands in for the LLM: the measure is named after its pills. */
const autoName = (tokens: Tok[]) => tokens.map(labelOf).join(" ");

/**
 * V7: the measure's custom expression, typed as pills like the metric's bar:
 * aggregations of columns, joined by + − × ÷ and parentheses. A function
 * pill like "Sum of …" holds a calculation on each row, like Price × Quantity.
 */
export function PillExpressionStep({
  table,
  onCreated,
  onBack,
  onCancel,
}: {
  table: string;
  onCreated: (measureId: string) => void;
  /** Backspace with nothing typed: back to the table. */
  onBack: () => void;
  onCancel: () => void;
}) {
  const { queryFor, createFromClause, databaseId, isReady } =
    useInlineMeasures();
  const { data: database } = useGetDatabaseQuery(
    databaseId != null ? { id: databaseId } : skipToken,
  );
  const [query, setQuery] = useState<Lib.Query | null>(null);
  const [tokens, setTokens] = useState<Tok[]>([]);
  /** The function pill being typed in, or null for the top level. */
  const [slot, setSlot] = useState<string | null>(null);
  const [text, setText] = useState("");
  const [isFocused, setIsFocused] = useState(true);
  /** Save measure: the expression compiled, waiting for its name. */
  const [naming, setNaming] = useState<Lib.ExpressionClause | null>(null);
  const [error, setError] = useState<string | null>(null);
  const loadQuery = useLatest(queryFor);

  useEffect(() => {
    if (!isReady) {
      return;
    }
    let isCurrent = true;
    loadQuery.current(table).then((next) => isCurrent && setQuery(next));
    return () => {
      isCurrent = false;
    };
  }, [isReady, loadQuery, table]);

  const name = autoName(tokens);

  const columns = useMemo(() => {
    if (query == null) {
      return [];
    }
    return Lib.visibleColumns(query, -1)
      .filter(
        (column) => !Lib.displayInfo(query, -1, column).isImplicitlyJoinable,
      )
      .map((column) => ({
        name: Lib.displayInfo(query, -1, column).displayName,
        icon: getColumnIcon(column),
      }));
  }, [query]);

  const slotToken = tokens.find(
    (token): token is Extract<Tok, { kind: "fn" }> =>
      token.kind === "fn" && token.key === slot,
  );
  const level = slotToken ? slotToken.inner : tokens;

  const setLevel = (next: Tok[]) => {
    setError(null);
    setTokens(
      slotToken
        ? tokens.map((token) =>
            token.key === slotToken.key ? { ...slotToken, inner: next } : token,
          )
        : next,
    );
  };

  const items = useMemo(
    () => itemsFor(columns, slotToken != null),
    [columns, slotToken],
  );
  const matches = search(items, text);
  const list = useSuggestionList(matches, text);

  const push = (...added: Tok[]) => setLevel([...level, ...added]);

  const pick = (item: BarItem) => {
    const [kind, fnId] = item.id.split(":");
    const fn: Fn = isFn(fnId) ? fnId : "count";
    setText("");
    setError(null);
    if (kind === "op") {
      typeOp(fnId);
      return;
    }
    if (kind === "col") {
      const column: Tok = {
        kind: "col",
        key: newKey(),
        column: item.id.slice("col::".length),
      };
      if (slotToken) {
        setLevel(joined(level, column));
      } else {
        // A column on its own isn't a measure: it's summed, which can change.
        setTokens(
          joined(tokens, {
            kind: "fn",
            key: newKey(),
            fn: "sum",
            inner: [column],
          }),
        );
      }
      return;
    }
    // A summary inside a summary isn't allowed: it goes after the summary.
    if (kind === "fn") {
      const key = newKey();
      setTokens(joined(tokens, { kind: "fn", key, fn, inner: [] }));
      setSlot(key);
    } else {
      setTokens(
        joined(tokens, { kind: "agg", key: newKey(), fn, column: null }),
      );
      setSlot(null);
    }
  };

  const typeOp = (op: string, number?: string) => {
    const opened = level.filter((t) => t.kind === "op" && t.op === "(").length;
    const closed = level.filter((t) => t.kind === "op" && t.op === ")").length;
    const numberToken: Tok[] = number
      ? [{ kind: "num", key: newKey(), value: number }]
      : [];
    // `)` with nothing open inside a summary closes the summary.
    if (op === ")" && slotToken && opened === closed) {
      setLevel([...level, ...numberToken]);
      setSlot(null);
      return;
    }
    const opToken: Tok = { kind: "op", key: newKey(), op };
    const last = level[level.length - 1];
    const isBinary = BINARY_OPS.includes(op);
    if (numberToken.length > 0) {
      setLevel([...joined(level, ...numberToken), opToken]);
    } else if (
      isBinary &&
      last?.kind === "op" &&
      BINARY_OPS.includes(last.op)
    ) {
      // Two operators in a row: the new one replaces the other.
      setLevel([...level.slice(0, -1), opToken]);
    } else if (op === "(") {
      setLevel(joined(level, opToken));
    } else {
      push(opToken);
    }
  };

  // Save measure: a valid expression asks for its name, prefilled.
  const save = () => {
    if (query == null || tokens.length === 0) {
      return;
    }
    if (tokens.some((token) => token.kind === "col")) {
      setError("Put columns inside a summary, like Sum(Total)");
      return;
    }
    const { error, expressionClause } = diagnoseAndCompile({
      source: toSource(tokens),
      expressionMode: "aggregation",
      query,
      stageIndex: -1,
      availableColumns: Lib.expressionableColumns(query, -1),
      database,
    });
    if (error || expressionClause == null) {
      setError(error?.message ?? "This expression isn't complete.");
      return;
    }
    setSlot(null);
    setNaming(expressionClause);
  };

  const create = async (measureName: string) => {
    if (query == null || naming == null) {
      return;
    }
    const measureId = await createFromClause(
      table,
      query,
      naming,
      measureName,
    ).catch(() => null);
    if (measureId) {
      onCreated(measureId);
    } else {
      setNaming(null);
      setError(SAVE_ERROR);
    }
  };

  if (query == null) {
    return (
      <span className={P.bar}>
        <span className={P.table}>
          <Icon name="table" size={12} />
          {table}
        </span>
        <span className={P.divider} />
        <Loader size="xs" />
      </span>
    );
  }

  const input = (
    <Popover
      opened={isFocused && matches.length > 0}
      position="bottom-start"
      offset={6}
      shadow="md"
      width={DROPDOWN_WIDTH}
    >
      <Popover.Target>
        <input
          key={slot ?? "top"}
          className={P.input}
          value={text}
          size={Math.max(text.length, tokens.length === 0 ? 30 : 2)}
          placeholder={
            tokens.length === 0 ? "Sum of Total, or a calculation" : ""
          }
          aria-label="Expression"
          autoFocus
          onFocus={() => setIsFocused(true)}
          onBlur={() => setIsFocused(false)}
          onChange={(event) => {
            const value = event.target.value;
            const last = value.slice(-1);
            const before = value.slice(0, -1).trim();
            if (last in OPS && (before === "" || NUMBER.test(before))) {
              typeOp(last, before || undefined);
              setText("");
              return;
            }
            if (last === " " && NUMBER.test(before)) {
              setLevel(
                joined(level, { kind: "num", key: newKey(), value: before }),
              );
              setText("");
              return;
            }
            setText(value);
          }}
          onKeyDown={(event) => {
            if (list.handleKeyDown(event, pick)) {
              return;
            }
            if (event.key === "Enter") {
              event.preventDefault();
              if (NUMBER.test(text)) {
                setLevel(
                  joined(level, { kind: "num", key: newKey(), value: text }),
                );
                setText("");
              } else if (slotToken) {
                setSlot(null);
              } else if (text === "") {
                save();
              }
            }
            if (event.key === "Escape") {
              event.preventDefault();
              if (slotToken) {
                setSlot(null);
              } else {
                onCancel();
              }
            }
            if (event.key === "Backspace" && text === "") {
              event.preventDefault();
              if (slotToken && level.length === 0) {
                setTokens(tokens.filter((t) => t.key !== slotToken.key));
                setSlot(null);
              } else if (level.length > 0) {
                setLevel(level.slice(0, -1));
              } else {
                onBack();
              }
            }
          }}
        />
      </Popover.Target>
      <Popover.Dropdown p={0}>
        <SuggestionList
          items={matches}
          highlight={list.highlight}
          isSearching={text.trim() !== ""}
          onHover={list.setHighlight}
          onPick={pick}
        />
      </Popover.Dropdown>
    </Popover>
  );

  return (
    <Popover
      opened={naming != null}
      position="bottom-start"
      offset={6}
      shadow="md"
      width={DROPDOWN_WIDTH}
      trapFocus
      returnFocus={false}
      closeOnEscape={false}
      onClose={() => setNaming(null)}
    >
      <Popover.Target>
        <span className={P.bar}>
          <span className={P.table} onClick={onBack}>
            <Icon name="table" size={12} />
            {table}
          </span>
          <span className={P.divider} />
          {tokens.map((token) => (
            <TokenView
              key={token.key}
              token={token}
              input={token.key === slot ? input : null}
              onEnter={() => setSlot(token.key)}
              onOpChange={(key, op) => setTokens(withOp(tokens, key, op))}
            />
          ))}
          {slot == null && naming == null && input}
          {tokens.length > 0 && naming == null && (
            <Tooltip
              label={error ?? "Save measure (Enter)"}
              opened={error != null || undefined}
            >
              <ActionIcon
                size="sm"
                variant="subtle"
                aria-label="Save measure"
                onMouseDown={(event) => event.preventDefault()}
                onClick={save}
              >
                <Icon
                  name="check"
                  c={error ? "feedback-negative" : "core-brand"}
                />
              </ActionIcon>
            </Tooltip>
          )}
        </span>
      </Popover.Target>
      <Popover.Dropdown p="sm">
        <SaveForm
          initialName={name}
          onBack={() => setNaming(null)}
          onCancel={(isEscape) => (isEscape ? onCancel() : setNaming(null))}
          onSave={create}
        />
      </Popover.Dropdown>
    </Popover>
  );
}

function TokenView({
  token,
  input,
  onEnter,
  onOpChange,
}: {
  token: Tok;
  input: ReactNode;
  onEnter: () => void;
  onOpChange: (key: string, op: string) => void;
}) {
  switch (token.kind) {
    case "agg":
      return <span className={P.summary}>{labelOf(token)}</span>;
    case "fn":
      // Like a custom expression: Sum ( … ), its parentheses the bar's operators.
      return (
        <>
          <span className={P.summary} onClick={onEnter}>
            {FUNCTIONS[token.fn].label}
          </span>
          <span className={P.op}>(</span>
          {token.inner.map((inner) => (
            <TokenView
              key={inner.key}
              token={inner}
              input={null}
              onEnter={onEnter}
              onOpChange={onOpChange}
            />
          ))}
          {input}
          <span className={cx(P.op, { [P.opPending]: input != null })}>)</span>
        </>
      );
    case "col":
      return <span className={P.chip}>{token.column}</span>;
    case "num":
      return <span className={P.op}>{token.value}</span>;
    case "op":
      if (!BINARY_OPS.includes(token.op)) {
        return <span className={P.op}>{labelOf(token)}</span>;
      }
      return (
        <Menu position="bottom" shadow="md">
          <Menu.Target>
            <UnstyledButton className={cx(P.op, P.opButton)}>
              {labelOf(token)}
            </UnstyledButton>
          </Menu.Target>
          <Menu.Dropdown>
            {BINARY_OPS.map((op) => (
              <Menu.Item
                key={op}
                ff="monospace"
                onClick={() => onOpChange(token.key, op)}
              >
                {OPS[op].label}
              </Menu.Item>
            ))}
          </Menu.Dropdown>
        </Menu>
      );
  }
}

function itemsFor(
  columns: { name: string; icon: IconName }[],
  isInSlot: boolean,
): BarItem[] {
  const operators: BarItem[] = Object.entries(OPS).map(([key, op], index) => ({
    id: `op:${key}`,
    label: op.label,
    hint: key,
    aliases: [key],
    ...(index === 0 ? { section: "Operators", sectionIcon: "calculator" } : {}),
  }));
  const columnItems: BarItem[] = columns.map((column, index) => ({
    id: `col::${column.name}`,
    label: column.name,
    icon: column.icon,
    ...(index === 0 ? { section: "Columns", sectionIcon: "table" } : {}),
  }));
  const summaries: BarItem[] = [
    {
      id: "agg:count",
      label: "Count",
      description: "of rows",
      icon: "sum",
      section: "Summaries",
      sectionIcon: "sum",
    },
    ...(["sum", "avg", "min", "max", "distinct"] as const).map(
      (fn): BarItem => ({
        id: `fn:${fn}`,
        label: FUNCTIONS[fn].label,
        description: "of a column or calculation",
        icon: "sum",
      }),
    ),
  ];
  return isInSlot
    ? [...columnItems, ...operators, ...summaries]
    : [...summaries, ...columnItems, ...operators];
}

import { useDisclosure } from "@mantine/hooks";
import type { ReactNode, Ref } from "react";

import type { IconName } from "metabase-types/api/icon";

import { ActionIcon, UnstyledButton } from "../../buttons";
import { FixedSizeIcon } from "../../icons/Icon";
import { Text } from "../../typography/Text";
import { Card } from "../Card";
import { type TestDestination, getTestLinkProps } from "../test-navigation";

import { TestResultIndicator } from "./TestResultIndicator";
import S from "./TestResultTree.module.css";
import type { TestResultOutcome, TestResultSet } from "./outcomes";
import { getResultSummary } from "./outcomes";

export interface TestResultTreeRow extends Partial<TestResultSet> {
  outcome?: TestResultOutcome;
  id: string;
  name: string;
  icon?: IconName;
  count?: string;
  status?: string;
  failed?: boolean;
  muted?: boolean;
  duration?: string;
  message?: string;
  change?: string;
  action?:
    | { kind: "select"; current: boolean; onSelect: () => void }
    | ({ kind: "open"; title: string } & TestDestination);
  result?: TestDestination;
  run?: {
    label: string;
    title?: string;
    onRun: () => void;
    disabled?: boolean;
    loading?: boolean;
  };
  children?: readonly TestResultTreeRow[];
  disclosureRef?: Ref<HTMLButtonElement>;
  note?: ReactNode;
}
export interface TestResultTreeProps {
  rows: readonly TestResultTreeRow[];
  labels: {
    tree: string;
    name: string;
    status: string;
    duration: string;
    message: string;
    change?: string;
  };
}

export function TestResultTree({ rows, labels }: TestResultTreeProps) {
  const showChange = labels.change != null;
  return (
    <Card
      component="section"
      role="region"
      aria-label={labels.tree}
      className={S.tree}
      withBorder
      p={0}
      shadow="none"
      data-change={showChange}
    >
      <div className={S.header}>
        <span>{labels.name}</span>
        <span>{labels.status}</span>
        <span className={S.duration}>{labels.duration}</span>
        <span className={S.message}>{labels.message}</span>
        {showChange && <span className={S.change}>{labels.change}</span>}
      </div>
      <Rows rows={rows} depth={0} showChange={showChange} />
    </Card>
  );
}

type RowsProps = Pick<TestResultTreeProps, "rows"> & {
  depth: number;
  showChange: boolean;
};

function Rows({ rows, depth, showChange }: RowsProps) {
  return (
    <ul className={S.list}>
      {rows.map((row) => (
        <TreeRow key={row.id} row={row} depth={depth} showChange={showChange} />
      ))}
    </ul>
  );
}

type TreeRowProps = Omit<RowsProps, "rows"> & { row: TestResultTreeRow };

function TreeRow({ row, depth, showChange }: TreeRowProps) {
  const [open, { toggle }] = useDisclosure(true);
  const { run, action, children, note } = row;
  const expandable = !!children?.length || note != null;
  const select = action?.kind === "select" ? action : undefined;
  const cells = (
    <Cells
      row={row}
      depth={depth}
      showChange={showChange}
      open={expandable ? open : undefined}
    />
  );
  return (
    <li>
      <div className={S.line}>
        {(expandable || select) && !row.result ? (
          <UnstyledButton
            ref={expandable ? row.disclosureRef : undefined}
            type="button"
            className={S.row}
            aria-expanded={expandable ? open : undefined}
            aria-current={select?.current}
            onClick={expandable ? toggle : select?.onSelect}
          >
            {cells}
          </UnstyledButton>
        ) : (
          <div className={S.row}>{cells}</div>
        )}
        {run && (
          <ActionIcon
            type="button"
            size="sm"
            variant="subtle"
            color="neutral"
            aria-label={run.label}
            title={run.title ?? run.label}
            disabled={run.disabled || run.loading}
            loading={run.loading}
            onClick={run.onRun}
          >
            <FixedSizeIcon name="play" size={12} aria-hidden />
          </ActionIcon>
        )}
      </div>
      {open && note}
      {open && !!children?.length && (
        <Rows rows={children} depth={depth + 1} showChange={showChange} />
      )}
    </li>
  );
}

function Cells({
  row,
  depth,
  showChange,
  open,
}: TreeRowProps & { open?: boolean }) {
  const { name, action, icon, result } = row;
  const title = (
    <span title={name} className={S.label}>
      {name}
    </span>
  );
  const status = <RowStatus row={row} />;
  return (
    <>
      <span
        className={S.name}
        style={{
          paddingInlineStart: `calc(${depth + (open === undefined ? 1 : 0)} * var(--indent))`,
        }}
      >
        {open !== undefined && (
          <FixedSizeIcon
            name={open ? "chevrondown" : "chevronright"}
            size={12}
            c="text-secondary"
            aria-hidden
          />
        )}
        {icon && (
          <FixedSizeIcon name={icon} size={15} c="text-secondary" aria-hidden />
        )}
        {action?.kind === "open" && (
          <a
            className={S.link}
            {...getTestLinkProps(action)}
            title={action.title}
          >
            {name}
          </a>
        )}
        {action?.kind === "select" && result && (
          <UnstyledButton
            type="button"
            className={S.label}
            aria-current={action.current}
            onClick={action.onSelect}
          >
            {name}
          </UnstyledButton>
        )}
        {(!action || (action.kind === "select" && !result)) && title}
        {row.count && (
          <Text component="span" size="sm" c="text-secondary" flex="none">
            {row.count}
          </Text>
        )}
      </span>
      {result ? (
        <a
          className={S.link}
          {...getTestLinkProps(result)}
          aria-description={name}
        >
          {status}
        </a>
      ) : (
        status
      )}
      <span className={S.duration}>{row.duration}</span>
      <span className={S.message} title={row.message}>
        {row.message}
      </span>
      {showChange && (
        <span className={S.change}>
          {row.change && <span className={S.badge}>{row.change}</span>}
        </span>
      )}
    </>
  );
}

function RowStatus({ row }: { row: TestResultTreeRow }) {
  const group =
    row.outcomes && (row.outcomes.length || row.incomplete || row.loading)
      ? getResultSummary({
          outcomes: row.outcomes,
          incomplete: row.incomplete,
          loading: row.loading,
        })
      : undefined;
  const outcome = group?.outcome ?? row.outcome;
  const label = group?.label ?? row.status;
  const failed = outcome === "failed" || row.failed;
  return (
    <span className={S.status} title={group?.title} data-outcome={outcome}>
      {outcome && <TestResultIndicator outcome={outcome} />}
      <Text
        component="span"
        c={
          failed
            ? "feedback-negative-strong"
            : row.muted
              ? "text-secondary"
              : undefined
        }
      >
        {label}
      </Text>
      {group && <span className={S.description}>{group.title}</span>}
    </span>
  );
}

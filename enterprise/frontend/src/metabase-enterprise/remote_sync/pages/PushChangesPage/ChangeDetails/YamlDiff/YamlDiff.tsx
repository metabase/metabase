import cx from "classnames";
import { useMemo, useState } from "react";
import { msgid, ngettext, t } from "ttag";

import { Box, Group, SegmentedControl, Text } from "metabase/ui";

import { getLineCounts } from "../../utils";
import type { YamlDiffLayout } from "../types";

import S from "./YamlDiff.module.css";
import {
  type DiffLine,
  getDiffLines,
  getDiffSections,
  getSplitRows,
} from "./utils";

type YamlDiffProps = {
  path: string | null;
  /** Where the file goes, when the change renames or moves it */
  newPath: string | null;
  before: string;
  after: string;
};

/** A diff of two YAML documents, inline or side by side, with the unchanged lines far from a change collapsed. */
export function YamlDiff({ path, newPath, before, after }: YamlDiffProps) {
  const [layout, setLayout] = useState<YamlDiffLayout>("unified");
  const lineCounts = useMemo(
    () => getLineCounts(before, after),
    [before, after],
  );
  const hasChanges = lineCounts.added > 0 || lineCounts.removed > 0;

  return (
    <Box className={S.diff} data-testid="yaml-diff">
      <Group
        className={S.header}
        justify="space-between"
        wrap="nowrap"
        px="md"
        py="sm"
      >
        <Group gap="sm" wrap="nowrap" miw={0}>
          {path && newPath ? (
            // Wraps instead of truncating, which would hide the new path
            <Text fz="sm" ff="monospace" className={S.movedPath}>
              {`${path} → ${newPath}`}
            </Text>
          ) : (
            <Text fz="sm" ff="monospace" truncate>
              {path ?? t`New file`}
            </Text>
          )}
          <Text fz="sm" fw="bold" className={S.addedCount}>
            {`+${lineCounts.added}`}
          </Text>
          <Text fz="sm" fw="bold" className={S.removedCount}>
            {`−${lineCounts.removed}`}
          </Text>
        </Group>
        <SegmentedControl
          value={layout}
          onChange={setLayout}
          data={[
            {
              value: "unified",
              icon: "layout_unified",
              ariaLabel: t`Inline`,
              withTooltip: true,
            },
            {
              value: "split",
              icon: "layout_split",
              ariaLabel: t`Side by side`,
              withTooltip: true,
            },
          ]}
          style={{ flexShrink: 0 }}
        />
      </Group>
      {hasChanges ? (
        <DiffTable before={before} after={after} layout={layout} />
      ) : (
        <Text c="text-secondary" p="md">{t`The YAML didn't change.`}</Text>
      )}
    </Box>
  );
}

type DiffTableProps = {
  before: string;
  after: string;
  layout: YamlDiffLayout;
};

function DiffTable({ before, after, layout }: DiffTableProps) {
  const sections = useMemo(
    () => getDiffSections(getDiffLines(before, after)),
    [before, after],
  );
  const [expandedIndexes, setExpandedIndexes] = useState<number[]>([]);

  return (
    <table className={S.table}>
      <colgroup>
        {layout === "unified" ? (
          <>
            <col className={S.numberColumn} />
            <col className={S.numberColumn} />
            <col className={S.markerColumn} />
            <col />
          </>
        ) : (
          <>
            <col className={S.numberColumn} />
            <col className={S.markerColumn} />
            <col />
            <col className={S.numberColumn} />
            <col className={S.markerColumn} />
            <col />
          </>
        )}
      </colgroup>
      {sections.map(({ isCollapsed, lines }, index) => (
        <tbody key={index}>
          {isCollapsed && !expandedIndexes.includes(index) ? (
            <ExpandRow
              lineCount={lines.length}
              columnCount={layout === "unified" ? 4 : 6}
              onExpand={() => setExpandedIndexes((prev) => [...prev, index])}
            />
          ) : layout === "unified" ? (
            lines.map((line, lineIndex) => (
              <tr key={lineIndex}>
                <NumberCell line={line} number={line.beforeNumber} />
                <NumberCell line={line} number={line.afterNumber} />
                <CodeCells line={line} />
              </tr>
            ))
          ) : (
            getSplitRows(lines).map((row, rowIndex) => (
              <tr key={rowIndex}>
                <SplitCells
                  line={row.before}
                  number={row.before?.beforeNumber ?? null}
                />
                <SplitCells
                  line={row.after}
                  number={row.after?.afterNumber ?? null}
                />
              </tr>
            ))
          )}
        </tbody>
      ))}
    </table>
  );
}

type ExpandRowProps = {
  lineCount: number;
  columnCount: number;
  onExpand: () => void;
};

function ExpandRow({ lineCount, columnCount, onExpand }: ExpandRowProps) {
  return (
    <tr>
      <td colSpan={columnCount}>
        <button type="button" className={S.expand} onClick={onExpand}>
          {ngettext(
            msgid`Show ${lineCount} unchanged line`,
            `Show ${lineCount} unchanged lines`,
            lineCount,
          )}
        </button>
      </td>
    </tr>
  );
}

type SplitCellsProps = {
  line: DiffLine | null;
  number: number | null;
};

function SplitCells({ line, number }: SplitCellsProps) {
  if (line == null) {
    return <td colSpan={3} className={S.empty} />;
  }
  return (
    <>
      <NumberCell line={line} number={number} />
      <CodeCells line={line} />
    </>
  );
}

type NumberCellProps = {
  line: DiffLine;
  number: number | null;
};

function NumberCell({ line, number }: NumberCellProps) {
  return <td className={cx(S.number, getLineClass(line))}>{number}</td>;
}

type CodeCellsProps = {
  line: DiffLine;
};

function CodeCells({ line }: CodeCellsProps) {
  return (
    <>
      <td className={cx(S.marker, getLineClass(line))}>{getMarker(line)}</td>
      <td className={cx(S.code, getLineClass(line))}>
        {line.tokens.map(({ text, className }, index) => (
          <span key={index} className={className}>
            {text}
          </span>
        ))}
      </td>
    </>
  );
}

function getLineClass({ type }: DiffLine) {
  switch (type) {
    case "added":
      return S.added;
    case "removed":
      return S.removed;
    case "context":
      return undefined;
  }
}

function getMarker({ type }: DiffLine) {
  switch (type) {
    case "added":
      return "+";
    case "removed":
      return "−";
    case "context":
      return null;
  }
}

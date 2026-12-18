import cx from "classnames";
import type { ReactNode } from "react";

import { Ellipsified, type TextProps } from "metabase/ui";

import type { DraftStep } from "../../../editor";

import S from "./PillPart.module.css";

type PillPartVariant =
  | "column"
  | "operator"
  | "operatorSymbol"
  | "value"
  | "expression";

const FONT_SIZE = "var(--filter-bar-font-size, var(--mantine-font-size-sm))";

const VARIANT_PROPS: Record<PillPartVariant, TextProps> = {
  column: { fw: "bold", maw: "13.875rem" },
  operator: {},
  operatorSymbol: { ff: "monospace" },
  value: { fw: "bold", maw: "12.1875rem" },
  expression: { ff: "monospace", fw: 500 },
};

const VARIANT_CLASS_NAMES: Record<PillPartVariant, string> = {
  column: S.column,
  operator: S.operator,
  operatorSymbol: S.operator,
  value: S.value,
  expression: S.expression,
};

type PillPartProps = {
  variant: PillPartVariant;
  part?: DraftStep;
  isTruncated?: boolean;
  tooltip?: ReactNode;
  alwaysShowTooltip?: boolean;
  children: ReactNode;
};

export const PillPart = ({
  variant,
  part,
  isTruncated = true,
  tooltip,
  alwaysShowTooltip,
  children,
}: PillPartProps) => (
  <Ellipsified
    className={cx(S.part, VARIANT_CLASS_NAMES[variant])}
    span
    c={undefined}
    fz={FONT_SIZE}
    lh={1.15}
    tooltip={tooltip}
    alwaysShowTooltip={alwaysShowTooltip}
    tooltipProps={{ multiline: true, maw: "20rem" }}
    data-part={part}
    {...VARIANT_PROPS[variant]}
    maw={isTruncated ? VARIANT_PROPS[variant].maw : "none"}
  >
    {children}
  </Ellipsified>
);

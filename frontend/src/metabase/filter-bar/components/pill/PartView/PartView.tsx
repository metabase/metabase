import { match } from "ts-pattern";

import type { DraftPart } from "../../../editor";
import type { FilterParts } from "../../../types";
import { useFilterBarContext } from "../../FilterBar/FilterBarContext";
import PartsS from "../PartsCommon.module.css";
import { PillPart } from "../PillPart/PillPart";

import { OperatorPart } from "./OperatorPart";
import { PillValues } from "./PillValues";
import { RangeParts } from "./RangeParts";

type PartViewProps = {
  part: DraftPart;
  isEditing?: boolean;
};

export const PartView = ({ part, isEditing = false }: PartViewProps) => {
  const { formatValues } = useFilterBarContext();

  return match(part)
    .with({ type: "column" }, ({ column }) => (
      <PillPart variant="column" part="column">
        {column.label}
      </PillPart>
    ))
    .with({ type: "operator" }, ({ operator }) => (
      <OperatorPart operator={operator} isEditing={isEditing} />
    ))
    .with({ type: "values" }, ({ parts, targetTree }) => {
      const format = (values: FilterParts) => formatValues(targetTree, values);
      return match(parts.operator.valueKind)
        .with("none", () => null)
        .with("range", () => <RangeParts parts={parts} formatValues={format} />)
        .otherwise((valueKind) =>
          isEditing ? (
            <PillPart variant="value" part="value" isTruncated={false}>
              {format(parts)}
              {valueKind === "multi" && (
                <span className={PartsS.comma}>{", "}</span>
              )}
            </PillPart>
          ) : (
            <PillValues parts={parts} formatValues={format} />
          ),
        );
    })
    .exhaustive();
};

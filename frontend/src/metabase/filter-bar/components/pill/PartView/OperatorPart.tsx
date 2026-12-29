import type { FilterOperator } from "../../../types";
import { PillPart } from "../PillPart/PillPart";

type OperatorPartProps = {
  operator: FilterOperator;
  isEditing?: boolean;
};

export const OperatorPart = ({
  operator,
  isEditing = false,
}: OperatorPartProps) => {
  if (operator.displayAsValue && !isEditing) {
    return (
      <PillPart variant="value" part="operator" isTruncated={false}>
        {operator.displayName}
      </PillPart>
    );
  }

  return (
    <PillPart
      variant={operator.symbol ? "operatorSymbol" : "operator"}
      part="operator"
    >
      {operator.symbol ?? operator.displayName}
    </PillPart>
  );
};

import type { FilterOperator } from "../../../types";
import { PillPart } from "../PillPart/PillPart";

type OperatorPartProps = {
  operator: FilterOperator;
};

export const OperatorPart = ({ operator }: OperatorPartProps) => (
  <PillPart
    variant={operator.symbol ? "operatorSymbol" : "operator"}
    part="operator"
  >
    {operator.symbol ?? operator.displayName}
  </PillPart>
);

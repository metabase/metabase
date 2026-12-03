import { t } from "ttag";

import { QueryDefinition } from "metabase/segments";
import {
  Icon,
  Transition,
  type TransitionProps,
  UnstyledButton,
} from "metabase/ui";
import type { DatasetQuery, TableId } from "metabase-types/api";

import S from "./Formula.module.css";

type FormulaProps = {
  type: "segment";
  definition: DatasetQuery;
  tableId: TableId;
  isExpanded: boolean;
  expandFormula: () => void;
  collapseFormula: () => void;
};

const TRANSITION: TransitionProps["transition"] = {
  in: {
    maxHeight: "150px",
  },
  out: {
    maxHeight: "0px",
  },
  transitionProperty: "max-height",
};

export const Formula = ({
  type,
  definition,
  tableId,
  isExpanded,
  expandFormula,
  collapseFormula,
}: FormulaProps) => (
  <div className={S.formula}>
    <UnstyledButton
      className={S.formulaHeader}
      w="100%"
      aria-expanded={isExpanded}
      onClick={isExpanded ? collapseFormula : expandFormula}
    >
      <Icon name="beaker" size={24} aria-hidden />
      <span className={S.formulaTitle}>{t`View the ${type} formula`}</span>
    </UnstyledButton>
    <Transition mounted={isExpanded} duration={300} transition={TRANSITION}>
      {(styles) => (
        <div className={S.formulaDefinition} style={styles}>
          <QueryDefinition
            className={S.formulaDefinitionInner}
            definition={definition}
            tableId={tableId}
          />
        </div>
      )}
    </Transition>
  </div>
);

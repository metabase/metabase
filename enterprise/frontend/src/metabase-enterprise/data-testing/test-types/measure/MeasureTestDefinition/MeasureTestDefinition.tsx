import { t } from "ttag";

import type { MeasureTest } from "metabase-types/api";

import { DataTestInputsSection } from "../../../components/DataTestInputsSection";
import { DataTestOutputSection } from "../../../components/DataTestOutputSection";

type MeasureTestDefinitionProps = {
  readonly test: MeasureTest;
};

export function MeasureTestDefinition({ test }: MeasureTestDefinitionProps) {
  return (
    <>
      <DataTestInputsSection
        description={t`The measure reads this test data instead of the real tables.`}
        inputs={test.inputs}
      />
      <DataTestOutputSection
        description={t`Checks on the value the measure computes.`}
        expectations={test.expectations}
      />
    </>
  );
}

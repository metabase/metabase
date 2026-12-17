import { t } from "ttag";

import { TestDataSection } from "metabase/ui";
import type { DataTestInput } from "metabase-types/api";

import { getTableName } from "../../utils";
import { getDataCardProps } from "../data-card";

import { useTestInputs } from "./use-test-inputs";

type DataTestInputsSectionProps = {
  description: string;
  inputs: DataTestInput[];
};

export function DataTestInputsSection({
  description,
  inputs,
}: DataTestInputsSectionProps) {
  const resolved = useTestInputs(inputs);
  return (
    <TestDataSection
      title={t`Inputs`}
      description={description}
      cards={resolved.map((input) => ({
        ...getDataCardProps(getTableName(input.table), input),
        icon: "table2",
        description: input.caption,
      }))}
    />
  );
}

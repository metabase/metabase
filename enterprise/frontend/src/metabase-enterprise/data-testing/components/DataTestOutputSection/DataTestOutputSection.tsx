import { t } from "ttag";

import { TestDataSection, getTestExpectationAnchor } from "metabase/ui";
import type { DataTestData, DataTestExpectation } from "metabase-types/api";

import { useScrollToExpectation } from "../../hooks/use-scroll-to-expectation";
import { getDataCardProps } from "../data-card";

type DataTestOutputSectionProps = {
  label?: string;
  description: string;
  expectations: DataTestExpectation[];
};

export function DataTestOutputSection({
  label = t`Output`,
  description,
  expectations,
}: DataTestOutputSectionProps) {
  useScrollToExpectation();

  return (
    <TestDataSection
      title={label}
      description={description}
      cards={expectations.map((expectation) => ({
        ...getDataCardProps(expectation.name, getExpectationData(expectation)),
        id: getTestExpectationAnchor(expectation.name),
        icon: "list",
        description: getExpectationDescription(expectation),
      }))}
    />
  );
}

function getExpectationDescription(expectation: DataTestExpectation) {
  switch (expectation.type) {
    case "equals":
      return t`Must hold exactly these rows`;
    case "empty":
      return t`This query must return no rows`;
  }
}

function getExpectationData(expectation: DataTestExpectation): DataTestData {
  if (expectation.type === "empty") {
    return { format: "sql", sql: expectation.sql };
  }
  return expectation;
}

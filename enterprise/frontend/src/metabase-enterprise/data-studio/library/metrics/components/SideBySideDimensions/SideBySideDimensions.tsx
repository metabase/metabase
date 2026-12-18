import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import type { DimensionVariant } from "metabase/common/metrics/definition-prototype";
import type { MetricPageParams } from "metabase/common/metrics/types";
import { MetricPageCard } from "metabase/metrics/components/MetricPageCard";
import { MetricPageShell } from "metabase/metrics/components/MetricPageShell";
import { useChosenExample } from "metabase/prototypes/metrics/definition_variants/exampleChoice";
import { V3SideBySide } from "metabase/prototypes/metrics/dimension_side_by_side/V3SideBySide";
import { V4AlienSpaceship } from "metabase/prototypes/metrics/dimension_side_by_side/V4AlienSpaceship";
import { V4SideBySide } from "metabase/prototypes/metrics/dimension_side_by_side/V4SideBySide";
import { V5SideBySide } from "metabase/prototypes/metrics/dimension_side_by_side/V5SideBySide";
import {
  sideBySideExample,
  v5SideBySideExample,
} from "metabase/prototypes/metrics/dimension_side_by_side/data";
import { useSavedMapping } from "metabase/prototypes/metrics/dimension_side_by_side/savedMappings";
import { useParams } from "metabase/router";
import { Flex, Paper } from "metabase/ui";

import { dataStudioMetricUrls } from "../../urls";
import { DataStudioMetricBreadcrumbs } from "../DataStudioMetricBreadcrumbs";

const BODIES = {
  "v3-side-by-side": V3SideBySide,
  "v4-side-by-side": V4SideBySide,
  "v4-alien-spaceship": V4AlienSpaceship,
  "v5-dimensions": V5SideBySide,
};

/**
 * The Dimensions tab as a side-by-side mapping prototype. A metric created in
 * this session shows its own dimensions, the rest a scripted example.
 */
export function SideBySideDimensions({
  variant,
}: {
  variant: Exclude<DimensionVariant, "none"> | "v5-dimensions";
}) {
  const { cardId } = useParams<MetricPageParams>();
  const [exampleId] = useChosenExample(variant, cardId ?? "");
  const example =
    variant === "v5-dimensions"
      ? v5SideBySideExample(exampleId)
      : sideBySideExample(exampleId);
  const Body = BODIES[variant];
  const savedMapping = useSavedMapping(cardId ?? "");
  const showsSavedMapping =
    variant === "v5-dimensions" && exampleId === undefined;

  return (
    <MetricPageCard cardId={cardId}>
      {(card) => (
        <PageContainer>
          <MetricPageShell
            card={card}
            urls={dataStudioMetricUrls}
            renderBreadcrumbs={(metric) => (
              <DataStudioMetricBreadcrumbs card={metric} />
            )}
            showAppSwitcher
            showDataStudioLink={false}
          />
          {/* Carded like the real Dimensions page; the body scrolls inside. */}
          <Paper
            withBorder
            shadow="none"
            flex={1}
            mih={0}
            display="flex"
            style={{ overflow: "hidden" }}
          >
            <Flex direction="column" flex={1} miw={0}>
              {showsSavedMapping && savedMapping ? (
                <V5SideBySide
                  key={card.id}
                  example={savedMapping}
                  saved={savedMapping}
                  cardId={cardId}
                />
              ) : variant === "v5-dimensions" ? (
                <V5SideBySide
                  key={example.id}
                  example={example}
                  cardId={cardId}
                />
              ) : (
                <Body key={example.id} example={example} />
              )}
            </Flex>
          </Paper>
        </PageContainer>
      )}
    </MetricPageCard>
  );
}

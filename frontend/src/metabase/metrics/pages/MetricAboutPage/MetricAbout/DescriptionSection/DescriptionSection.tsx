import type { ReactNode } from "react";
import { jt, msgid, ngettext, t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import { AboutSidebar } from "metabase/common/data-studio/components/AboutSidebar";
import { AboutHeader } from "metabase/common/data-studio/components/AboutSidebar/AboutHeader";
import { AboutSubSection } from "metabase/common/data-studio/components/AboutSidebar/AboutSubSection";
import { CardDescription } from "metabase/common/data-studio/components/AboutSidebar/CardDescription";
import { CardSourceSubSection } from "metabase/common/data-studio/components/AboutSidebar/CardSourceSubSection";
import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { MetadataRowLink } from "metabase/common/data-studio/components/AboutSidebar/MetadataRowLink";
import type { MetricUrls } from "metabase/common/metrics/types";
import {
  getUserIsAdmin,
  getUserIsEntitledAnalyst,
} from "metabase/current-user";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Text, Tooltip } from "metabase/ui";
import { getRelativeTime } from "metabase/utils/time-dayjs";
import {
  type Card as CardApiType,
  DEPENDENCY_TEST_GROUP_TYPES,
} from "metabase-types/api";

interface DescriptionSectionProps {
  card: CardApiType;
  urls: MetricUrls;
  /** Prototype (V7 tab rework): no About title, last updated at the bottom. */
  isCompact?: boolean;
  /** Prototype (V8): compact, but with the About title on top. */
  withAboutTitle?: boolean;
  /** Prototype: the tables of the formula's measures, when it has several. */
  sourceTables?: string[];
  /** Prototype (V7 non-admin): no Relationships, no Last updated, no empty description. */
  isNonAdmin?: boolean;
  /** Prototype (V7 non-admin): the formula, in a box above Source. */
  definition?: ReactNode;
}

export function DescriptionSection({
  card,
  urls,
  isCompact = false,
  withAboutTitle = false,
  sourceTables,
  isNonAdmin = false,
  definition,
}: DescriptionSectionProps) {
  const canSeeRelationships =
    useSelector(
      (state) => getUserIsAdmin(state) || getUserIsEntitledAnalyst(state),
    ) &&
    PLUGIN_DEPENDENCIES.isEnabled &&
    !isNonAdmin;

  const { dependentsCount, dependenciesCount } =
    PLUGIN_DEPENDENCIES.useGetDependenciesCount(
      { id: Number(card.id), type: "card" },
      { excludedGroupTypes: DEPENDENCY_TEST_GROUP_TYPES },
    );

  const dependenciesUrl = urls.dependencies(card.id);
  const showDescription = !isNonAdmin || Boolean(card.description);
  const descriptionGap = withAboutTitle ? "xl" : "xxl";

  return (
    <AboutSidebar
      data-testid="metric-description-sidebar"
      pt={isCompact ? 0 : undefined}
    >
      {!isCompact && <AboutHeader updatedAt={card.updated_at} />}
      {isCompact && withAboutTitle && (
        <Text fz="lg" fw={700} mb={showDescription ? 0 : "lg"}>{t`About`}</Text>
      )}
      {showDescription && <CardDescription card={card} />}
      {definition && (
        <AboutSubSection
          title={t`Definition`}
          mt={showDescription ? descriptionGap : 0}
        >
          {definition}
        </AboutSubSection>
      )}
      <CardSourceSubSection
        card={card}
        urls={urls}
        tableNames={sourceTables}
        mt={showDescription || definition ? descriptionGap : 0}
      />

      {canSeeRelationships && (
        <AboutSubSection title={t`Relationships`} mt="xxl">
          <MetadataCard>
            <MetadataRow icon="dependencies" muted={dependenciesCount === 0}>
              {dependenciesCount > 0 ? (
                <MetadataRowLink to={dependenciesUrl}>
                  {ngettext(
                    msgid`${dependenciesCount} dependency`,
                    `${dependenciesCount} dependencies`,
                    dependenciesCount,
                  )}
                </MetadataRowLink>
              ) : (
                t`No dependencies`
              )}
            </MetadataRow>
            <MetadataRow icon="dependent" muted={dependentsCount === 0}>
              {dependentsCount > 0
                ? jt`${(
                    <MetadataRowLink key="count" to={dependenciesUrl}>
                      {ngettext(
                        msgid`${dependentsCount} chart`,
                        `${dependentsCount} charts`,
                        dependentsCount,
                      )}
                    </MetadataRowLink>
                  )} ${ngettext(msgid`uses`, `use`, dependentsCount)} this metric`
                : t`No charts use this metric`}
            </MetadataRow>
          </MetadataCard>
        </AboutSubSection>
      )}
      {isCompact && !isNonAdmin && (
        <Tooltip label={<DateTime value={card.updated_at} />} offset={8}>
          <Text size="sm" c="text-secondary" w="fit-content" mt="xxl">
            {t`Last updated ${getRelativeTime(card.updated_at)}`}
          </Text>
        </Tooltip>
      )}
    </AboutSidebar>
  );
}

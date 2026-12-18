import { useState } from "react";
import { t } from "ttag";

import { getFormattedTime } from "metabase/common/components/DateTime";
import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { DataTestSection } from "metabase/common/data-studio/components/DataTestSection";
import { Button, Group, Text } from "metabase/ui";
import { formatDuration } from "metabase/utils/formatting";
import { useInvalidateHttpActionCacheMutation } from "metabase-enterprise/api";
import type {
  ActionTestResult,
  HttpAction,
  HttpActionCache,
  HttpActionOwnResponse,
} from "metabase-types/api";

import { MAX_CACHE_TTL_SECONDS } from "../../utils";
import { ChangeConfirmModal } from "../ChangeConfirmModal";
import { ValueSourceBadge } from "../HttpDefinitionParts";

import { getOverriddenCacheDirective } from "./utils";

const CACHE_ICON_NAME = "clock";

type HttpCacheSectionProps = {
  /** How long the service keeps a result; undefined while it doesn't cache. */
  ttlSeconds: number | undefined;
};

/** How long a service keeps a successful result of its actions, which each action can lower or turn off. */
export function HttpCacheSection({ ttlSeconds }: HttpCacheSectionProps) {
  return (
    <DataTestSection
      label={t`Cache`}
      description={[
        t`How long a successful result of its actions is reused, up to ${formatTtl(MAX_CACHE_TTL_SECONDS)}. An action can lower it, or turn it off.`,
        t`It's for a service whose calls only read. Every viewer shares a result, unless the request names the user or sends their identity, which keeps one per viewer.`,
        t`So a shared result tells a viewer that someone read the same parameters within that time. To keep that private, send the user's identity or use {{user.id}}.`,
      ].join(" ")}
    >
      <MetadataCard>
        <MetadataRow icon={CACHE_ICON_NAME} muted={ttlSeconds === undefined}>
          {ttlSeconds === undefined ? t`Doesn't cache` : formatTtl(ttlSeconds)}
        </MetadataRow>
      </MetadataCard>
    </DataTestSection>
  );
}

type HttpActionCacheSectionProps = {
  /** The action's own cache: `false` keeps no result, and a TTL lowers the service's. */
  cache: HttpActionOwnResponse["cache"];
  serviceCache: HttpActionCache;
  /** The saved action, whose cache can be cleared while it keeps results. */
  action: HttpAction;
  /** Whether the request may write, which a cache would then skip. */
  mayWrite: boolean;
  /** The last test that ran, whose `Cache-Control` the section notes when the setting overrides it. */
  testRun: ActionTestResult | undefined;
};

/**
 * The cache of an action of a service that caches, which the action can only lower or turn off: how long a result is
 * kept, and whether that's the service's.
 */
export function HttpActionCacheSection({
  cache,
  serviceCache,
  action,
  mayWrite,
  testRun,
}: HttpActionCacheSectionProps) {
  const ownTtlSeconds = cache === false ? undefined : cache?.ttl_seconds;
  const ttlSeconds =
    cache === false
      ? undefined
      : Math.min(ownTtlSeconds ?? Infinity, serviceCache.ttl_seconds);
  const isServiceTtl =
    ttlSeconds !== undefined &&
    (ownTtlSeconds === undefined || ownTtlSeconds > serviceCache.ttl_seconds);
  const overriddenDirective =
    ttlSeconds !== undefined
      ? getOverriddenCacheDirective(testRun, ttlSeconds)
      : undefined;

  return (
    <DataTestSection
      label={t`Cache`}
      description={t`How long a successful result is reused. The action can only lower the service's, or turn it off. Every viewer shares a result, unless the request names the user or sends their identity.`}
    >
      <MetadataCard>
        <MetadataRow
          icon={CACHE_ICON_NAME}
          rightSection={
            <ValueSourceBadge source={isServiceTtl ? "service" : undefined} />
          }
        >
          {ttlSeconds === undefined ? t`Doesn't cache` : formatTtl(ttlSeconds)}
        </MetadataRow>
      </MetadataCard>
      {ttlSeconds !== undefined && <CacheClearButton action={action} />}
      {mayWrite && ttlSeconds !== undefined && (
        <Text c="text-secondary">{t`Only cache a request that reads, such as a GraphQL query.`}</Text>
      )}
      {overriddenDirective !== undefined && (
        <Text c="text-secondary">
          {t`The last test response says Cache-Control: ${overriddenDirective}. The setting here overrides it.`}
        </Text>
      )}
    </DataTestSection>
  );
}

/**
 * Clears the result cache of a saved action on every server, after a confirmation, and says when it was last cleared.
 * The cache is runtime state, not the action's definition.
 */
function CacheClearButton({ action }: { action: HttpAction }) {
  const [isConfirming, setIsConfirming] = useState(false);
  const [invalidateCache] = useInvalidateHttpActionCacheMutation();
  const invalidatedAt = action.cache_invalidated_at;

  return (
    <Group gap="md">
      <Button onClick={() => setIsConfirming(true)}>{t`Clear cache`}</Button>
      {invalidatedAt !== null && invalidatedAt !== undefined && (
        <Text c="text-secondary">
          {t`Last cleared ${getFormattedTime(invalidatedAt)}`}
        </Text>
      )}
      {isConfirming && (
        <ChangeConfirmModal
          title={t`Clear the cache?`}
          message={t`Every server drops this action's stored results. The next calls reach the service.`}
          confirmButtonText={t`Clear cache`}
          successMessage={t`Cache cleared`}
          onConfirm={() => invalidateCache({ id: action.id }).unwrap()}
          onClose={() => setIsConfirming(false)}
        />
      )}
    </Group>
  );
}

function formatTtl(ttlSeconds: number): string {
  return formatDuration(ttlSeconds, {
    duration_unit: "second",
    duration_style: "narrow",
  });
}

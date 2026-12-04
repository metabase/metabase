import type { ReactNode } from "react";
import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Group, Text } from "metabase/ui";
import type { ActionTestResult } from "metabase-types/api";

import {
  type HttpActionErrors,
  type HttpRequestDraft,
  MAX_CACHE_TTL_SECONDS,
  getCacheRefusal,
  getErrorMessages,
} from "../../hooks/use-http-action-draft";
import { NUMBER_INPUT_WIDTH } from "../../utils";
import { HttpActionErrorList } from "../HttpActionErrorList";
import { OptionalNumberInput } from "../OptionalNumberInput";

import { getOverriddenCacheDirective } from "./utils";

const CACHE_KEY = "http_action.response.cache";

type HttpCacheSectionProps = {
  /** Undefined while the action doesn't cache. */
  ttlSeconds: number | undefined;
  request: HttpRequestDraft;
  /** The last test that ran, whose `Cache-Control` the field notes when the setting overrides it. */
  testRun: ActionTestResult | undefined;
  errors: HttpActionErrors;
  readOnly: boolean;
  /** Shown beside the field: what can be done with the saved action's cache. */
  cacheActions?: ReactNode;
  onChange: (ttlSeconds: number | undefined) => void;
};

export function HttpCacheSection({
  ttlSeconds,
  request,
  testRun,
  errors,
  readOnly,
  cacheActions,
  onChange,
}: HttpCacheSectionProps) {
  const refusal = getCacheRefusal(request);
  // a cache the request can't have stays editable, so that it can be cleared; its error says why
  const isRefused = refusal !== undefined && ttlSeconds === undefined;
  const isReadUnsure =
    ttlSeconds !== undefined &&
    request.method === "POST" &&
    request.bodyType !== "graphql";
  const overriddenDirective =
    ttlSeconds !== undefined
      ? getOverriddenCacheDirective(testRun, ttlSeconds)
      : undefined;

  return (
    <TitleSection
      withCard={false}
      asRegion
      label={t`Cache`}
      description={[
        t`Reuse a successful result for this many seconds, up to ${MAX_CACHE_TTL_SECONDS}. Empty doesn't cache.`,
        t`It's for a request that only reads. Every viewer shares a result, unless the request names the user or sends their identity, which keeps one per viewer.`,
        t`So a shared result tells a viewer that someone read the same parameters within that time. To keep that private, send the user's identity or use {{user.id}}.`,
      ].join(" ")}
    >
      <Group gap="md">
        <Group gap="sm" wrap="nowrap">
          <OptionalNumberInput
            maw={NUMBER_INPUT_WIDTH}
            value={ttlSeconds}
            placeholder={t`Off`}
            allowDecimal={false}
            allowNegative={false}
            disabled={readOnly || isRefused}
            aria-label={t`Reuse a successful result for`}
            onChange={onChange}
          />
          <Text>{t`seconds`}</Text>
        </Group>
        {cacheActions}
      </Group>
      {isRefused && <Text c="text-secondary">{refusal}</Text>}
      {isReadUnsure && (
        <Text c="text-secondary">{t`Only cache a request that reads, such as a GraphQL query.`}</Text>
      )}
      {overriddenDirective !== undefined && (
        <Text c="text-secondary">
          {t`The last test response says Cache-Control: ${overriddenDirective}. The setting here overrides it.`}
        </Text>
      )}
      <HttpActionErrorList messages={getErrorMessages(errors, CACHE_KEY)} />
    </TitleSection>
  );
}

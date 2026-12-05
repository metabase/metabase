import { useFormikContext } from "formik";
import type { ReactNode } from "react";
import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Group, Text } from "metabase/ui";
import type { ActionTestResult } from "metabase-types/api";

import {
  type HttpRequestFormValues,
  MAX_CACHE_TTL_SECONDS,
  getCacheRefusal,
} from "../../hooks/use-http-request-form";
import { NUMBER_INPUT_WIDTH } from "../../utils";
import { ErrorList, NumberField } from "../HttpActionForm";

import { getOverriddenCacheDirective } from "./utils";

const CACHE_KEY = "http_action.response.cache";
const TTL_KEY = `${CACHE_KEY}.ttl_seconds`;

type HttpCacheSectionProps = {
  /** The last test that ran, whose `Cache-Control` the field notes when the setting overrides it. */
  testRun: ActionTestResult | undefined;
  /** Shown beside the field: what can be done with the saved action's cache. */
  cacheActions?: ReactNode;
};

export function HttpCacheSection({
  testRun,
  cacheActions,
}: HttpCacheSectionProps) {
  const { values } = useFormikContext<HttpRequestFormValues>();
  const { request, response } = values.http_action;
  const ttlSeconds = response.cache?.ttl_seconds;
  const refusal = getCacheRefusal(request);
  // a cache the request can't have stays editable, so that it can be cleared; the server says why it can't stay
  const isRefused = refusal !== undefined && ttlSeconds === undefined;
  const isReadUnsure =
    ttlSeconds !== undefined &&
    request.method === "POST" &&
    request.body.type !== "graphql";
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
          <NumberField
            name={TTL_KEY}
            maw={NUMBER_INPUT_WIDTH}
            placeholder={t`Off`}
            allowDecimal={false}
            allowNegative={false}
            disabled={isRefused}
            aria-label={t`Reuse a successful result for`}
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
      <ErrorList prefix={CACHE_KEY} fieldKeys={[TTL_KEY]} />
    </TitleSection>
  );
}

import type { ReactNode } from "react";
import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Group, Stack, Switch, Text } from "metabase/ui";
import { duration } from "metabase/utils/formatting";
import type {
  HttpActionCache,
  HttpActionProviderDefinition,
} from "metabase-types/api";

import {
  type HttpActionErrors,
  getErrorMessages,
} from "../../hooks/use-http-action-draft";
import { CACHE_KEY } from "../../hooks/use-http-provider-action-draft";
import { NUMBER_INPUT_WIDTH } from "../../utils";
import { HttpActionErrorList } from "../HttpActionErrorList";
import { OptionalNumberInput } from "../OptionalNumberInput";

const MS_PER_SECOND = 1000;

type TemplateCacheSectionProps = {
  templateCache: HttpActionCache;
  /** How the action narrows the template's cache. */
  cache: HttpActionProviderDefinition["cache"];
  errors: HttpActionErrors;
  readOnly: boolean;
  /** Shown beside the field: what can be done with the saved action's cache. */
  cacheActions?: ReactNode;
  onChange: (cache: HttpActionProviderDefinition["cache"]) => void;
};

/** The cache of a template that caches its result, which the action can only lower or turn off. */
export function TemplateCacheSection({
  templateCache,
  cache,
  errors,
  readOnly,
  cacheActions,
  onChange,
}: TemplateCacheSectionProps) {
  const isOff = cache === false;
  const templateDuration = duration(templateCache.ttl_seconds * MS_PER_SECOND);

  return (
    <TitleSection
      withCard={false}
      asRegion
      label={t`Cache`}
      description={t`How long a successful result is reused, in seconds. The action can only lower the template's, or turn it off. Every viewer shares a result, unless the request names the user or sends their identity.`}
    >
      <Stack gap="md">
        <Group gap="md">
          <Group gap="sm" wrap="nowrap">
            <OptionalNumberInput
              maw={NUMBER_INPUT_WIDTH}
              value={typeof cache === "object" ? cache.ttl_seconds : undefined}
              placeholder={String(templateCache.ttl_seconds)}
              allowDecimal={false}
              allowNegative={false}
              disabled={readOnly || isOff}
              aria-label={t`Reuse a successful result for`}
              onChange={(ttlSeconds) =>
                onChange(
                  ttlSeconds !== undefined
                    ? { ttl_seconds: ttlSeconds }
                    : undefined,
                )
              }
            />
            <Text>{t`seconds`}</Text>
          </Group>
          <Text c="text-secondary">{t`${templateDuration}, from the template`}</Text>
          {cacheActions}
        </Group>
        <Switch
          label={t`Don't cache`}
          checked={isOff}
          disabled={readOnly}
          onChange={(event) =>
            onChange(event.currentTarget.checked ? false : undefined)
          }
        />
        <HttpActionErrorList messages={getErrorMessages(errors, CACHE_KEY)} />
      </Stack>
    </TitleSection>
  );
}

import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Group, Stack, Switch, Text } from "metabase/ui";
import { duration } from "metabase/utils/formatting";
import type {
  HttpActionCache,
  HttpActionProviderDefinition,
  HttpProviderAction,
} from "metabase-types/api";

import { NUMBER_INPUT_WIDTH } from "../../utils";
import { HttpActionCacheClearButton } from "../HttpActionCache";
import { ErrorList, NumberField, useHttpActionField } from "../HttpActionForm";

import { CACHE_KEY } from "./utils";

const TTL_KEY = `${CACHE_KEY}.ttl_seconds`;
const MS_PER_SECOND = 1000;

type TemplateCacheSectionProps = {
  templateCache: HttpActionCache;
  /** The saved action, whose cache can be cleared while it keeps results; undefined for a new one. */
  action: HttpProviderAction | undefined;
};

/** The cache of a template that caches its result, which the action can only lower or turn off. */
export function TemplateCacheSection({
  templateCache,
  action,
}: TemplateCacheSectionProps) {
  const {
    value: cache,
    setValue,
    readOnly,
  } = useHttpActionField<HttpActionProviderDefinition["cache"]>(CACHE_KEY, {
    keepBlank: true,
  });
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
            <NumberField
              name={TTL_KEY}
              maw={NUMBER_INPUT_WIDTH}
              placeholder={String(templateCache.ttl_seconds)}
              allowDecimal={false}
              allowNegative={false}
              disabled={isOff}
              aria-label={t`Reuse a successful result for`}
            />
            <Text>{t`seconds`}</Text>
          </Group>
          <Text c="text-secondary">{t`${templateDuration}, from the template`}</Text>
          {action !== undefined &&
            action.http_action_provider.cache !== false && (
              <HttpActionCacheClearButton
                actionId={action.id}
                invalidatedAt={action.cache_invalidated_at}
              />
            )}
        </Group>
        <Switch
          label={t`Don't cache`}
          checked={isOff}
          disabled={readOnly}
          onChange={(event) =>
            setValue(event.currentTarget.checked ? false : undefined)
          }
        />
        <ErrorList prefix={CACHE_KEY} fieldKeys={[TTL_KEY]} />
      </Stack>
    </TitleSection>
  );
}

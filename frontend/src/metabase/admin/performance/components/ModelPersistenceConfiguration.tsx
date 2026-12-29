import type { ChangeEvent } from "react";
import { useEffect, useState } from "react";
import { c, msgid, ngettext, t } from "ttag";

import { ModelCachingScheduleWidget } from "metabase/admin/settings/components/widgets/ModelCachingScheduleWidget/ModelCachingScheduleWidget";
import {
  useDisablePersistMutation,
  useEnablePersistMutation,
  useSetRefreshScheduleMutation,
} from "metabase/api";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { useDocsUrl, useToast } from "metabase/common/hooks";
import { PLUGIN_TRANSFORMS } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import {
  getApplicationName,
  getShowMetabaseLinks,
} from "metabase/selectors/whitelabel";
import { useSetting } from "metabase/settings";
import {
  SettingsPageWrapper,
  SettingsSection,
} from "metabase/settings-components";
import { Switch, Text } from "metabase/ui";

import ModelPersistenceConfigurationS from "./ModelPersistenceConfiguration.module.css";
import { PerformancePageContent } from "./PerformancePageContent";

const getModelCachingOptions = () => [
  {
    value: "0 0 0/1 * * ? *",
    // this has to be plural because it's plural elsewhere and it cannot be both a singular message ID and a
    // plural message ID
    label: ngettext(msgid`Hour`, `Hours`, 1),
  },
  {
    value: "0 0 0/2 * * ? *",
    label: t`2 hours`,
  },
  {
    value: "0 0 0/3 * * ? *",
    label: t`3 hours`,
  },
  {
    value: "0 0 0/6 * * ? *",
    label: t`6 hours`,
  },
  {
    value: "0 0 0/12 * * ? *",
    label: t`12 hours`,
  },
  {
    value: "0 0 0 ? * * *",
    label: t`24 hours`,
  },
  {
    value: "custom",
    label: t`Custom…`,
  },
];

export const ModelPersistenceConfiguration = () => {
  const showMetabaseLinks = useSelector(getShowMetabaseLinks);

  const modelPersistenceEnabledInAPI = useSetting("persisted-models-enabled");

  const [modelPersistenceEnabled, setModelPersistenceEnabled] = useState(false);
  useEffect(() => {
    setModelPersistenceEnabled(modelPersistenceEnabledInAPI);
  }, [modelPersistenceEnabledInAPI]);

  const modelCachingSchedule = useSetting(
    "persisted-model-refresh-cron-schedule",
  );

  const [sendToast, removeToast] = useToast();
  const [enablePersist] = useEnablePersistMutation();
  const [disablePersist] = useDisablePersistMutation();
  const [setRefreshSchedule] = useSetRefreshScheduleMutation();

  const showLoadingToast = async () => {
    const result = await sendToast({
      icon: "info",
      message: t`Loading...`,
    });
    // Unjustified type cast. FIXME
    return result?.payload?.id as number;
  };

  const resolveWithToasts = async (promises: Promise<any>[]) => {
    let loadingToastId;
    try {
      loadingToastId = await showLoadingToast();
      await Promise.all(promises);
      sendToast({ message: "Saved" });
    } catch (e) {
      sendToast({
        variant: "negative",
        message: t`An error occurred`,
      });
    } finally {
      if (loadingToastId !== undefined) {
        removeToast(loadingToastId);
      }
    }
  };

  const applicationName = useSelector(getApplicationName);

  const onSwitchChanged = async (e: ChangeEvent<HTMLInputElement>) => {
    const shouldEnable = e.target.checked;
    setModelPersistenceEnabled(shouldEnable);
    const promise = shouldEnable
      ? enablePersist().unwrap()
      : disablePersist().unwrap();
    // The mutations invalidate session-properties, which refetches settings.
    await resolveWithToasts([promise]);
  };

  const { url: docsUrl } = useDocsUrl(
    "data-modeling/models/model-persistence",
    {
      utm: {
        utm_campaign: "model_persistence",
        utm_content: "performance_settings",
      },
    },
  );

  return (
    <PerformancePageContent>
      <SettingsPageWrapper
        title={t`Model persistence`}
        description={t`Enable model persistence to make your models (and the queries that use them) load faster.`}
      >
        <SettingsSection
          className={ModelPersistenceConfigurationS.Explanation}
          maw="40rem"
        >
          {modelPersistenceEnabled && (
            <PLUGIN_TRANSFORMS.ModelPersistenceAlert triggeredFrom="performance_page" />
          )}
          <Text>
            {c(
              '{0} is either "Metabase" or the customized name of the application.',
            )
              .t`This will create a table for each of your models in a dedicated schema. ${applicationName} will refresh them on a schedule. Questions and queries that use your models will query these tables.`}
            {showMetabaseLinks && (
              <>
                {" "}
                <ExternalLink
                  key="model-caching-link"
                  href={docsUrl}
                >{t`Learn more`}</ExternalLink>
              </>
            )}
          </Text>
          <DelayedLoadingAndErrorWrapper
            error={null}
            loading={modelPersistenceEnabled === undefined}
          >
            <Switch
              label={
                <Text fw="bold">
                  {modelPersistenceEnabled ? t`Enabled` : t`Disabled`}
                </Text>
              }
              onChange={onSwitchChanged}
              checked={modelPersistenceEnabled}
            />
          </DelayedLoadingAndErrorWrapper>

          {/* modelCachingSchedule is sometimes undefined but TS thinks it is always a string */}
          {modelPersistenceEnabled && modelCachingSchedule && (
            <div>
              <ModelCachingScheduleWidget
                value={modelCachingSchedule}
                options={getModelCachingOptions()}
                onChange={async (value: string) => {
                  await resolveWithToasts([
                    setRefreshSchedule({ cron: value }).unwrap(),
                  ]);
                }}
              />
            </div>
          )}
        </SettingsSection>
      </SettingsPageWrapper>
    </PerformancePageContent>
  );
};

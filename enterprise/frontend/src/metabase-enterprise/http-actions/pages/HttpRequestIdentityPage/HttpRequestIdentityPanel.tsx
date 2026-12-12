import { useMemo } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { Link } from "metabase/common/components/Link";
import { SetByEnvVar } from "metabase/common/components/SetByEnvVar";
import { PaneHeaderActions } from "metabase/common/data-studio/components/PaneHeader";
import { useHasTokenFeature, useMetadataToasts } from "metabase/common/hooks";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormTextarea,
} from "metabase/forms";
import { useDispatch } from "metabase/redux";
import { useAdminSetting } from "metabase/settings";
import { isSettingSetFromEnvVar } from "metabase/settings-components";
import { Group, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { EnterpriseApi, listTag } from "metabase-enterprise/api";

import { DataActionsHeader } from "../../components/DataActionsTabs";
import { FormSection } from "../../components/HttpActionForm";
import { IdentityTrustAlert } from "../../components/IdentityTrustAlert";
import { SHORT_INPUT_WIDTH, parseOrigins } from "../../utils";

type IdentityValues = {
  /** Undefined once the field is emptied. */
  origins: string | undefined;
};

/**
 * The setup of the user's identity that actions can send: JWT SSO, whose secret signs it, and the origins that may
 * receive it, under the section's header, which holds the form's Cancel and Save as an action's page does.
 */
export function HttpRequestIdentityPanel() {
  const hasJwtFeature = useHasTokenFeature("sso_jwt");
  // Signing needs only the shared secret, not the rest of JWT login. /api/setting masks a stored secret and leaves out
  // one that an env var sets.
  const { settingDetails: sharedSecret, isLoading } =
    useAdminSetting("jwt-shared-secret");
  const isSharedSecretSet =
    hasJwtFeature &&
    (Boolean(sharedSecret?.value) || (sharedSecret?.is_env_setting ?? false));
  const {
    value: origins,
    settingDetails: originsDetails,
    updateSetting,
  } = useAdminSetting("http-request-identity-allowed-origins");
  const isOriginsSetFromEnv = isSettingSetFromEnvVar(originsDetails);
  const { sendSuccessToast } = useMetadataToasts();
  const dispatch = useDispatch();
  const initialValues = useMemo<IdentityValues>(
    () => ({ origins: (origins ?? []).join("\n") }),
    [origins],
  );

  const handleSubmit = async (values: IdentityValues) => {
    const response = await updateSetting({
      key: "http-request-identity-allowed-origins",
      value: parseOrigins(values.origins ?? ""),
      toast: false,
    });
    if (response.error) {
      // the setting's refusals are all about the origins, in a message that names no field
      throw {
        data: { errors: { origins: getErrorMessage(response.error) } },
      };
    }
    // an action that sends the user's identity needs setup while no origin may receive it
    dispatch(EnterpriseApi.util.invalidateTags([listTag("action")]));
    sendSuccessToast(t`Changes saved`);
  };

  return (
    <FormProvider
      initialValues={initialValues}
      enableReinitialize
      onSubmit={handleSubmit}
    >
      {({ dirty, isSubmitting, resetForm, submitForm }) => (
        <Form>
          <DataActionsHeader
            actions={
              !isOriginsSetFromEnv && (
                <PaneHeaderActions
                  isDirty={dirty}
                  isSaving={isSubmitting}
                  onSave={submitForm}
                  onCancel={() => resetForm()}
                />
              )
            }
          />
          <FormSection
            label={t`Identity`}
            description={t`An action that sends the user's identity signs it with the JWT SSO secret, and only sends it to the origins below.`}
          >
            <Group gap="md">
              {!isLoading && (
                <Text>
                  {isSharedSecretSet
                    ? t`The JWT SSO secret is set.`
                    : t`The JWT SSO secret isn't set, so no action can send the user's identity.`}
                </Text>
              )}
              {hasJwtFeature && (
                <Link to={Urls.jwtAuthenticationSettings()} variant="brand">
                  {t`JWT SSO settings`}
                </Link>
              )}
            </Group>
            {isSharedSecretSet && <IdentityTrustAlert />}
            <Stack gap="md" align="flex-start">
              <FormTextarea
                name="origins"
                label={t`Origins that receive the identity`}
                description={t`One per line, such as https://api.example.com.`}
                w={SHORT_INPUT_WIDTH}
                minRows={3}
                readOnly={isOriginsSetFromEnv}
              />
              {isOriginsSetFromEnv ? (
                <SetByEnvVar varName={originsDetails.env_name} />
              ) : (
                <FormErrorMessage />
              )}
            </Stack>
          </FormSection>
          <LeaveRouteConfirmModal isEnabled={dirty && !isSubmitting} />
        </Form>
      )}
    </FormProvider>
  );
}

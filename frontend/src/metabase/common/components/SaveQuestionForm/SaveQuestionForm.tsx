import cx from "classnames";
import { c, t } from "ttag";

import { FormCollectionAndDashboardPicker } from "metabase/common/collections/containers/FormCollectionAndDashboardPicker";
import {
  canSaveToDashboard,
  getEntityTypeFromCardType,
} from "metabase/common/collections/utils";
import { FormDashboardTabSelect } from "metabase/common/components/FormDashboardTabSelect";
import { FormFooter } from "metabase/common/components/FormFooter";
import { getPlaceholder } from "metabase/common/components/SaveQuestionForm/util";
import {
  Form,
  FormErrorMessage,
  FormRadioGroup,
  FormSubmitButton,
  FormTextInput,
  FormTextarea,
} from "metabase/forms";
import { Button, Radio, Stack, useIsInModal } from "metabase/ui";

import type { OmniPickerItem } from "../Pickers";

import S from "./SaveQuestionForm.module.css";
import { useSaveQuestionContext } from "./context";

export const SaveQuestionForm = ({
  onCancel,
  onSaveSuccess,
}: {
  onCancel?: () => void;
  onSaveSuccess?: () => void;
}) => {
  const {
    question,
    originalQuestion,
    showSaveType,
    values,
    targetCollection,
    saveToDashboard,
  } = useSaveQuestionContext();

  const isInModal = useIsInModal();

  const nameInputPlaceholder = getPlaceholder(question.type());
  const isDashboardQuestion = !!question.dashboardId();
  const isAnalysis = question.type() === "product-analysis";
  const originalName = originalQuestion?.displayName();

  const title = isDashboardQuestion
    ? t`Save changes or save as new?`
    : t`Replace or save as new?`;
  const replaceOptionName = isAnalysis
    ? t`Replace original analysis, "${originalName}"`
    : t`Replace original question, "${originalName}"`;
  const overwriteOptionName = isDashboardQuestion
    ? t`Save changes`
    : replaceOptionName;
  const createOptionName = isAnalysis
    ? t`Save as new analysis`
    : t`Save as new question`;

  const entityType = getEntityTypeFromCardType(question.type());
  const models: OmniPickerItem["model"][] = canSaveToDashboard(entityType)
    ? ["collection", "dashboard"]
    : ["collection"];

  const showPickerInput =
    values.saveType === "create" && !targetCollection && !saveToDashboard;

  return (
    <Form>
      <Stack gap={isInModal ? "xl" : "lg"}>
        {showSaveType && (
          <FormRadioGroup name="saveType" label={title}>
            <Stack gap="sm">
              <Radio
                name={overwriteOptionName}
                value="overwrite"
                label={overwriteOptionName}
                classNames={{
                  labelWrapper: S.labelWrapper,
                  label: cx(S.label, {
                    [S.labelActive]: values.saveType === "overwrite",
                  }),
                }}
              />
              <Radio
                name={createOptionName}
                value="create"
                classNames={{
                  label: cx(S.label, {
                    [S.labelActive]: values.saveType === "create",
                  }),
                }}
                label={createOptionName}
              />
            </Stack>
          </FormRadioGroup>
        )}
        {values.saveType === "create" && (
          <>
            <FormTextInput
              name="name"
              label={t`Name`}
              placeholder={nameInputPlaceholder}
            />
            <FormTextarea
              name="description"
              label={t`Description`}
              minRows={4}
              placeholder={t`It's optional but oh, so helpful`}
            />
            {showPickerInput && (
              <FormCollectionAndDashboardPicker
                collectionIdFieldName="collection_id"
                dashboardIdFieldName="dashboard_id"
                title={t`Where do you want to save this?`}
                entityType={entityType}
                collectionPickerModalProps={{
                  models,
                }}
              />
            )}
            <FormDashboardTabSelect
              name="dashboard_tab_id"
              label={c("'this' refers to the question that's being saved")
                .t`Which tab should this go on?`}
              dashboardId={values.dashboard_id}
            />
          </>
        )}
      </Stack>
      <FormFooter pageProps={{ mt: "lg" }}>
        <FormErrorMessage inline />
        <Button onClick={onCancel}>{t`Cancel`}</Button>
        <FormSubmitButton
          label={t`Save`}
          data-testid="save-question-button"
          variant="filled"
          onSuccess={onSaveSuccess}
          data-autofocus
        />
      </FormFooter>
    </Form>
  );
};

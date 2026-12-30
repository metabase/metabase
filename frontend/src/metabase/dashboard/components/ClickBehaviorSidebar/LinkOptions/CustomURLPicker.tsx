import { useDisclosure } from "@mantine/hooks";
import { useCallback, useMemo } from "react";
import { t } from "ttag";
import * as Yup from "yup";

import { hasColumnLevelClickBehavior } from "metabase/dashboard/utils";
import {
  Form,
  FormProvider,
  FormSubmitButton,
  FormTextInput,
} from "metabase/forms";
import { Button, Icon, Modal, Stack, Text } from "metabase/ui";
import type { UiParameter } from "metabase-lib/v1/parameters/types";
import type {
  ArbitraryCustomDestinationClickBehavior,
  ClickBehavior,
  DashboardCard,
} from "metabase-types/api";

import { SidebarItem } from "../SidebarItem";

import { ValuesYouCanReference } from "./ValuesYouCanReference";

interface Props {
  dashcard: DashboardCard;
  clickBehavior: ArbitraryCustomDestinationClickBehavior;
  parameters: UiParameter[];
  updateSettings: (settings: ClickBehavior) => void;
}

export function CustomURLPicker({
  clickBehavior,
  updateSettings,
  dashcard,
  parameters,
}: Props) {
  const hasLinkTemplate = !!clickBehavior.linkTemplate;
  const [modalOpened, { open: openModal, close: closeModal }] =
    useDisclosure(!hasLinkTemplate);
  const handleReset = useCallback(() => {
    updateSettings({
      type: clickBehavior.type,
      // @ts-expect-error allow resetting
      linkType: null,
    });
  }, [clickBehavior, updateSettings]);

  return (
    <>
      <Button.Group>
        <Button
          justify="flex-start"
          leftSection={<Icon name="link" />}
          size="lg"
          variant="filled"
          flex="1 1 auto"
          onClick={openModal}
        >
          <SidebarItem.Name>
            {hasLinkTemplate ? clickBehavior.linkTemplate : t`URL`}
          </SidebarItem.Name>
        </Button>
        <Button
          onClick={handleReset}
          miw="3rem"
          size="lg"
          variant="filled"
          rightSection={<Icon name="close" />}
        />
      </Button.Group>
      <Modal
        density="relaxed"
        opened={modalOpened}
        onClose={closeModal}
        title={t`Enter a URL to link to`}
        size="lg"
      >
        <CustomURLForm
          clickBehavior={clickBehavior}
          updateSettings={updateSettings}
          dashcard={dashcard}
          parameters={parameters}
          onClose={closeModal}
        />
      </Modal>
    </>
  );
}

interface CustomURLFormValues {
  linkTemplate: string;
  linkTextTemplate?: string;
}

interface CustomURLFormProps extends Props {
  onClose: () => void;
}

function CustomURLForm({
  clickBehavior,
  updateSettings,
  dashcard,
  parameters,
  onClose,
}: CustomURLFormProps) {
  const initialValues = useMemo(
    () =>
      getInitialValues(
        clickBehavior.linkTemplate,
        clickBehavior.linkTextTemplate,
      ),
    [clickBehavior.linkTemplate, clickBehavior.linkTextTemplate],
  );
  const validationSchema = useMemo(getValidationSchema, []);

  const handleSubmit = useCallback(
    ({ linkTemplate, linkTextTemplate }: CustomURLFormValues) => {
      updateSettings({ ...clickBehavior, linkTemplate, linkTextTemplate });
      onClose();
    },
    [clickBehavior, onClose, updateSettings],
  );

  return (
    <FormProvider<CustomURLFormValues>
      initialValues={initialValues}
      validationSchema={validationSchema}
      onSubmit={handleSubmit}
    >
      <Form>
        <Stack gap="xl">
          <Text>
            {t`You can insert the value of a column or dashboard filter using its name, like this: {{some_column}}`}
          </Text>
          <FormTextInput
            data-autofocus
            name="linkTemplate"
            aria-label={t`URL`}
            placeholder={t`e.g. http://acme.com/id/\{\{user_id\}\}`}
          />
          {hasColumnLevelClickBehavior(dashcard) && (
            <FormTextInput
              name="linkTextTemplate"
              label={t`Customize link text (optional)`}
              placeholder={t`E.x. Details for {{Column Name}}`}
            />
          )}
          <ValuesYouCanReference dashcard={dashcard} parameters={parameters} />
        </Stack>
        <Modal.Footer>
          <FormSubmitButton variant="filled" label={t`Done`} />
        </Modal.Footer>
      </Form>
    </FormProvider>
  );
}

function getInitialValues(
  linkTemplate: ArbitraryCustomDestinationClickBehavior["linkTemplate"],
  linkTextTemplate: ArbitraryCustomDestinationClickBehavior["linkTextTemplate"],
): CustomURLFormValues {
  return { linkTemplate: linkTemplate ?? "", linkTextTemplate };
}

function getValidationSchema(): Yup.SchemaOf<CustomURLFormValues> {
  return Yup.object({
    linkTemplate: Yup.string().required(t`URL is required`),
    linkTextTemplate: Yup.string(),
  });
}

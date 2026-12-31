import { type JSX, useCallback, useMemo } from "react";
import { t } from "ttag";
import * as Yup from "yup";

import {
  getTimelineIcons,
  getTimelineName,
} from "metabase/common/utils/timelines";
import { dayjs } from "metabase/dayjs";
import {
  Form,
  FormDateInput,
  FormErrorMessage,
  FormProvider,
  FormSelect,
  FormSubmitButton,
  FormTextInput,
  FormTextarea,
} from "metabase/forms";
import {
  ActionIcon,
  Button,
  DefaultSelectItem,
  Flex,
  Icon,
  Modal,
  Stack,
  TimeInput,
} from "metabase/ui";
import * as Errors from "metabase/utils/errors";
import type {
  FormattingSettings,
  IconName,
  Timeline,
  TimelineEventData,
} from "metabase-types/api";

import FormArchiveButton from "../FormArchiveButton";

import {
  getTimeInputValue,
  getTimestampWithDate,
  getTimestampWithTime,
} from "./utils";

const EVENT_SCHEMA = Yup.object({
  name: Yup.string().required(Errors.required).max(255, Errors.maxLength),
  description: Yup.string().nullable().max(255, Errors.maxLength),
  timestamp: Yup.string().required(Errors.required),
  time_matters: Yup.boolean(),
  icon: Yup.string().required(Errors.required),
  timeline_id: Yup.string(),
});

type TimelineEventFormData = Omit<TimelineEventData, "timeline_id"> & {
  timeline_id: string | undefined;
};

export interface EventFormOwnProps {
  initialValues: TimelineEventData;
  timelines?: Timeline[];
  onSubmit: (data: TimelineEventData) => void;
  onArchive?: () => void;
  onCancel?: () => void;
}

export interface EventFormStateProps {
  formattingSettings?: FormattingSettings;
}

export type EventFormProps = EventFormOwnProps & EventFormStateProps;

const EventForm = ({
  initialValues,
  timelines = [],
  formattingSettings,
  onSubmit,
  onArchive,
  onCancel,
}: EventFormProps): JSX.Element => {
  const isNew = initialValues.id == null;
  const dateSettings = formattingSettings?.["type/Temporal"];

  const iconOptions = useMemo(() => {
    return getTimelineIcons();
  }, []);

  const timelineOptions = useMemo(() => {
    return timelines.map((t) => ({
      label: getTimelineName(t),
      value: String(t.id),
    }));
  }, [timelines]);

  const preparedInitialValues: TimelineEventFormData = {
    ...initialValues,
    timestamp: initialValues.timestamp || dayjs().utc(true).toISOString(),
    timeline_id: initialValues.timeline_id
      ? String(initialValues.timeline_id)
      : undefined,
  };

  const handleSubmit = useCallback(
    (values: TimelineEventFormData) => {
      return onSubmit({
        ...values,
        timeline_id: values.timeline_id
          ? parseInt(values.timeline_id, 10)
          : undefined,
      });
    },
    [onSubmit],
  );

  return (
    <FormProvider
      initialValues={preparedInitialValues}
      validationSchema={EVENT_SCHEMA}
      onSubmit={handleSubmit}
    >
      {({ dirty, values, setFieldValue }) => (
        <Form disabled={!dirty} data-testid="event-form">
          <Stack gap="xl">
            <FormTextInput
              name="name"
              label={t`Event name`}
              placeholder={t`Product launch`}
              // The form can mount after the modal opens (while loading), when the
              // modal no longer looks for `data-autofocus`
              autoFocus
              data-autofocus
            />
            <Flex align="end" gap="lg">
              <FormDateInput
                name="timestamp"
                title={t`Date`}
                flex={1}
                valueFormat={dateSettings?.date_style?.replace(
                  /\//g,
                  dateSettings.date_separator ?? "/",
                )}
                onChange={(date) => {
                  if (date) {
                    setFieldValue(
                      "timestamp",
                      getTimestampWithDate(
                        values.timestamp,
                        date,
                        values.time_matters,
                      ),
                    );
                  }
                }}
              />
              {values.time_matters ? (
                <Flex gap="xxs" align="end">
                  <TimeInput
                    value={getTimeInputValue(values.timestamp)}
                    name="date"
                    label={t`Time`}
                    flex={1}
                    onChange={(time) => {
                      if (time) {
                        setFieldValue(
                          "timestamp",
                          getTimestampWithTime(values.timestamp, time),
                        );
                      }
                    }}
                  />
                  <ActionIcon
                    size="sm"
                    mb="xxs"
                    onClick={() => setFieldValue("time_matters", false)}
                    aria-label={t`Remove time`}
                    variant="subtle"
                  >
                    <Icon name="close" />
                  </ActionIcon>
                </Flex>
              ) : (
                <Button
                  onClick={() => setFieldValue("time_matters", true)}
                >{t`Add time`}</Button>
              )}
            </Flex>
            <FormTextarea
              name="description"
              label={t`Description`}
              description={t`You can add links and formatting via markdown`}
              minRows={6}
              nullable
            />
            <FormSelect
              name="icon"
              label={t`Icon`}
              fw="bold"
              data={iconOptions}
              leftSection={values.icon ? <Icon name={values.icon} /> : null}
              renderOption={({ option }) => (
                <DefaultSelectItem
                  value={option.value}
                  label={option.label}
                  // Unjustified type cast. FIXME
                  icon={option.value as IconName}
                />
              )}
            />
            {timelines?.length > 1 && (
              <FormSelect
                name="timeline_id"
                label={t`Timeline`}
                data={timelineOptions}
              />
            )}
          </Stack>
          <Modal.Footer>
            <FormErrorMessage inline flex={1} />
            {!isNew && (
              <FormArchiveButton onClick={onArchive}>
                {t`Archive event`}
              </FormArchiveButton>
            )}
            <Button type="button" onClick={onCancel}>
              {t`Cancel`}
            </Button>
            <FormSubmitButton
              variant="filled"
              disabled={!dirty}
              label={isNew ? t`Create` : t`Update`}
            />
          </Modal.Footer>
        </Form>
      )}
    </FormProvider>
  );
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default EventForm;

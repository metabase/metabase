import cx from "classnames";
import {
  useCallback,
  useEffect,
  useMemo,
  useReducer,
  useRef,
  useState,
} from "react";
import { t } from "ttag";
import _ from "underscore";

import { ExportSettingsWidget } from "metabase/common/components/ExportSettingsWidget";
import CS from "metabase/css/core/index.css";
import {
  type DashboardNotificationDraft,
  getHandlerDetails,
  getNotificationDashcards,
} from "metabase/notifications/dashboard-subscription";
import { Box, Checkbox, Group, Icon, Switch, Text, Tooltip } from "metabase/ui";
import type {
  ExportFormat,
  NotificationHandlerDetails,
  SubscriptionSupportingCard,
} from "metabase-types/api";

import S from "./EmailAttachmentPicker.module.css";

const DEFAULT_ATTACHMENT_TYPE: AttachmentType = "csv";

type AttachmentType = "csv" | "xlsx";

function getCardIdPair(card: SubscriptionSupportingCard): string {
  return card.id + "|" + card.dashboard_card_id;
}

function getAttachmentTypeFor(
  cards: SubscriptionSupportingCard[],
): AttachmentType | null {
  if (cards.some((c) => c.include_xls)) {
    return "xlsx";
  } else if (cards.some((c) => c.include_csv)) {
    return "csv";
  }
  return null;
}

function getInitialFormattingState(
  cards: SubscriptionSupportingCard[],
): boolean {
  if (cards.length > 0) {
    return cards.some((card) => !!card.format_rows);
  }
  return true;
}

function getInitialPivotingState(cards: SubscriptionSupportingCard[]): boolean {
  if (cards.length > 0) {
    return cards.some((card) => !!card.pivot_results);
  }
  return false;
}

function getInitialAttachmentOnlyState(
  notification: DashboardNotificationDraft,
): boolean {
  return notification.handlers.some(
    (handler) => !!handler.details?.attachment_only,
  );
}

/** The notification with `details` merged into the details of every handler. */
function withHandlerDetails(
  notification: DashboardNotificationDraft,
  details: Partial<NotificationHandlerDetails>,
): DashboardNotificationDraft {
  return {
    ...notification,
    handlers: notification.handlers.map((handler) => ({
      ...handler,
      details: { ...getHandlerDetails(handler.details), ...details },
    })),
  };
}

function calculateStateFromCards(
  cards: SubscriptionSupportingCard[],
  notification: DashboardNotificationDraft,
) {
  const selectedCards = cards.filter(
    (card) => card.include_csv || card.include_xls,
  );
  return {
    isEnabled: selectedCards.length > 0,
    selectedAttachmentType:
      getAttachmentTypeFor(selectedCards) || DEFAULT_ATTACHMENT_TYPE,
    selectedCardIds: new Set(selectedCards.map(getCardIdPair)),
    isFormattingEnabled: getInitialFormattingState(selectedCards),
    isPivotingEnabled: getInitialPivotingState(selectedCards),
    isAttachmentOnly: getInitialAttachmentOnlyState(notification),
  };
}

type ExportOptionsState = {
  isFormattingEnabled: boolean;
  isPivotingEnabled: boolean;
  isAttachmentOnly: boolean;
};

type ExportOptionsAction =
  | { type: "TOGGLE_FORMATTING" }
  | { type: "TOGGLE_PIVOTING" }
  | { type: "TOGGLE_ATTACHMENT_ONLY" }
  | { type: "DISABLE_ATTACHMENT_ONLY" }
  | { type: "SET_ALL"; payload: ExportOptionsState };

function exportOptionsReducer(
  state: ExportOptionsState,
  action: ExportOptionsAction,
): ExportOptionsState {
  switch (action.type) {
    case "TOGGLE_FORMATTING":
      return { ...state, isFormattingEnabled: !state.isFormattingEnabled };
    case "TOGGLE_PIVOTING":
      return { ...state, isPivotingEnabled: !state.isPivotingEnabled };
    case "TOGGLE_ATTACHMENT_ONLY":
      return { ...state, isAttachmentOnly: !state.isAttachmentOnly };
    case "DISABLE_ATTACHMENT_ONLY":
      return { ...state, isAttachmentOnly: false };
    case "SET_ALL":
      return action.payload;
    default:
      return state;
  }
}

const INITIAL_EXPORT_OPTIONS: ExportOptionsState = {
  isFormattingEnabled: true,
  isPivotingEnabled: false,
  isAttachmentOnly: false,
};

type EmailAttachmentPickerProps = {
  notification: DashboardNotificationDraft;
  setNotification: (notification: DashboardNotificationDraft) => void;
  cards: SubscriptionSupportingCard[];
  allowDownload: boolean | undefined;
};

export function EmailAttachmentPicker({
  notification,
  setNotification,
  cards,
  allowDownload,
}: EmailAttachmentPickerProps) {
  const [isEnabled, setIsEnabled] = useState(false);
  const [selectedAttachmentType, setSelectedAttachmentType] =
    useState<AttachmentType>(DEFAULT_ATTACHMENT_TYPE);
  const [selectedCardIds, setSelectedCardIds] = useState<Set<string>>(
    new Set(),
  );
  const [exportOptions, dispatchExportOptions] = useReducer(
    exportOptionsReducer,
    INITIAL_EXPORT_OPTIONS,
  );

  const { isFormattingEnabled, isPivotingEnabled, isAttachmentOnly } =
    exportOptions;

  const updatePulseCards = useCallback(
    /*
     * Reaches into the parent component (via setNotification) to update its dashcards'
     * include_{csv,xls} values based on this component's state.
     */
    (
      attachmentType: AttachmentType,
      cardIds: Set<string>,
      options: ExportOptionsState,
    ) => {
      const isXls = attachmentType === "xlsx";
      const isCsv = attachmentType === "csv";

      setSelectedAttachmentType(attachmentType);

      const withDetails = withHandlerDetails(notification, {
        attachment_only: options.isAttachmentOnly,
      });
      setNotification({
        ...withDetails,
        payload: {
          ...withDetails.payload,
          dashboard_subscription_dashcards: getNotificationDashcards(
            cards.map((card) => ({
              ...card,
              include_csv: cardIds.has(getCardIdPair(card)) && isCsv,
              include_xls: cardIds.has(getCardIdPair(card)) && isXls,
              format_rows: isCsv && options.isFormattingEnabled,
              pivot_results:
                card.display === "pivot" && options.isPivotingEnabled,
            })),
          ),
        },
      });
    },
    [cards, notification, setNotification],
  );

  // Sync state from cards on mount and when cards/notification change
  const isInitialMount = useRef(true);
  const prevComputedStateRef = useRef<ReturnType<
    typeof calculateStateFromCards
  > | null>(null);

  useEffect(() => {
    const newState = calculateStateFromCards(cards, notification);
    const prev = prevComputedStateRef.current;

    const applyState = (isInitial: boolean) => {
      prevComputedStateRef.current = newState;

      if (isInitial) {
        setIsEnabled(newState.isEnabled);
        setSelectedAttachmentType(newState.selectedAttachmentType);
        setSelectedCardIds(newState.selectedCardIds);
      } else {
        // Preserve enabled state if it was already enabled
        setIsEnabled((prevEnabled) => newState.isEnabled || prevEnabled);
        // Only update attachment type if there are selected cards
        setSelectedAttachmentType((prevType) =>
          newState.selectedCardIds.size === 0
            ? prevType
            : newState.selectedAttachmentType,
        );
        setSelectedCardIds((prevIds) =>
          _.isEqual(newState.selectedCardIds, prevIds)
            ? prevIds
            : newState.selectedCardIds,
        );
      }

      dispatchExportOptions({
        type: "SET_ALL",
        payload: {
          isFormattingEnabled: newState.isFormattingEnabled,
          isPivotingEnabled: newState.isPivotingEnabled,
          isAttachmentOnly: newState.isAttachmentOnly,
        },
      });
    };

    if (isInitialMount.current) {
      isInitialMount.current = false;
      applyState(true);
      return;
    }

    // Skip if nothing meaningful changed
    const hasNoMeaningfulChanges =
      prev &&
      (prev.isEnabled || !newState.isEnabled) &&
      prev.selectedAttachmentType === newState.selectedAttachmentType &&
      _.isEqual(prev.selectedCardIds, newState.selectedCardIds) &&
      prev.isFormattingEnabled === newState.isFormattingEnabled &&
      prev.isPivotingEnabled === newState.isPivotingEnabled &&
      prev.isAttachmentOnly === newState.isAttachmentOnly;

    if (hasNoMeaningfulChanges) {
      return;
    }

    applyState(false);
  }, [cards, notification]);

  const canAttachFiles = !!allowDownload;

  // Whether to attach a server-rendered PDF of the whole dashboard, stored per-handler in
  // `details.include_pdf` alongside `attachment_only`. The BE reads it on the email path.
  const includePdf =
    canAttachFiles &&
    notification.handlers.some((handler) => !!handler.details?.include_pdf);

  const canConfigurePivoting = cards.some((card) => card.display === "pivot");
  const areAllSelected = cards.length === selectedCardIds.size;
  const areOnlySomeSelected =
    selectedCardIds.size > 0 && selectedCardIds.size < cards.length;

  const disabledReason = !canAttachFiles
    ? t`You don't have permission to download results and therefore cannot attach files to subscriptions.`
    : null;

  const allCardIds = useMemo(() => new Set(cards.map(getCardIdPair)), [cards]);

  const cardIdsToCards = useCallback(
    (cardIds: Set<string>) =>
      cards.filter((card) => cardIds.has(getCardIdPair(card))),
    [cards],
  );

  const toggleAttach = useCallback(
    /*
     * Called when attachments are enabled/disabled at all
     */
    (includeAttachment: boolean) => {
      if (!includeAttachment) {
        const emptySet = new Set<string>();
        setSelectedCardIds(emptySet);
        // Keep "send only attachments" on if a PDF is still attached; otherwise clear it.
        updatePulseCards(selectedAttachmentType, emptySet, {
          ...exportOptions,
          isAttachmentOnly: includePdf ? exportOptions.isAttachmentOnly : false,
        });
      }

      setIsEnabled(includeAttachment);
      if (!includeAttachment && !includePdf) {
        dispatchExportOptions({ type: "DISABLE_ATTACHMENT_ONLY" });
      }
    },
    [selectedAttachmentType, updatePulseCards, exportOptions, includePdf],
  );

  const onToggleIncludePdf = useCallback(
    (checked: boolean) => {
      // When no attachments remain (no PDF and no files), "send only" is meaningless — clear it.
      const noAttachmentsLeft = !checked && !isEnabled;
      setNotification(
        withHandlerDetails(notification, {
          include_pdf: checked,
          ...(noAttachmentsLeft ? { attachment_only: false } : {}),
        }),
      );
      if (noAttachmentsLeft) {
        dispatchExportOptions({ type: "DISABLE_ATTACHMENT_ONLY" });
      }
    },
    [notification, setNotification, isEnabled],
  );

  const setAttachmentType = useCallback(
    /*
     * Called when the attachment type toggle (csv/xls) is clicked
     */
    (format: ExportFormat) => {
      if (format === "csv" || format === "xlsx") {
        updatePulseCards(format, selectedCardIds, exportOptions);
      }
    },
    [selectedCardIds, updatePulseCards, exportOptions],
  );

  const onToggleCard = useCallback(
    (card: SubscriptionSupportingCard) => {
      const id = getCardIdPair(card);
      const attachmentType =
        getAttachmentTypeFor(cardIdsToCards(selectedCardIds)) ||
        selectedAttachmentType;

      const next = new Set(selectedCardIds);
      if (next.has(id)) {
        next.delete(id);
      } else {
        next.add(id);
      }

      setSelectedCardIds(next);
      updatePulseCards(attachmentType, next, exportOptions);
    },
    [
      cardIdsToCards,
      selectedCardIds,
      selectedAttachmentType,
      updatePulseCards,
      exportOptions,
    ],
  );

  const onToggleAll = useCallback(() => {
    /*
     * Called when (de)select-all checkbox is clicked
     */
    const attachmentType =
      getAttachmentTypeFor(cardIdsToCards(selectedCardIds)) ||
      selectedAttachmentType;
    const newSelectedCardIds =
      cards.length === selectedCardIds.size ? new Set<string>() : allCardIds;

    setSelectedCardIds(newSelectedCardIds);
    updatePulseCards(attachmentType, newSelectedCardIds, exportOptions);
  }, [
    allCardIds,
    cardIdsToCards,
    cards.length,
    selectedCardIds,
    selectedAttachmentType,
    updatePulseCards,
    exportOptions,
  ]);

  const onToggleFormatting = useCallback(() => {
    const newOptions = {
      ...exportOptions,
      isFormattingEnabled: !isFormattingEnabled,
    };
    dispatchExportOptions({ type: "TOGGLE_FORMATTING" });
    updatePulseCards(selectedAttachmentType, selectedCardIds, newOptions);
  }, [
    selectedAttachmentType,
    selectedCardIds,
    updatePulseCards,
    exportOptions,
    isFormattingEnabled,
  ]);

  const onTogglePivoting = useCallback(() => {
    const newOptions = {
      ...exportOptions,
      isPivotingEnabled: !isPivotingEnabled,
    };
    dispatchExportOptions({ type: "TOGGLE_PIVOTING" });
    updatePulseCards(selectedAttachmentType, selectedCardIds, newOptions);
  }, [
    selectedAttachmentType,
    selectedCardIds,
    updatePulseCards,
    exportOptions,
    isPivotingEnabled,
  ]);

  const onToggleAttachmentOnly = useCallback(
    (checked: boolean) => {
      const newOptions = {
        ...exportOptions,
        isAttachmentOnly: checked,
      };
      dispatchExportOptions({ type: "TOGGLE_ATTACHMENT_ONLY" });
      updatePulseCards(selectedAttachmentType, selectedCardIds, newOptions);
    },
    [selectedAttachmentType, selectedCardIds, updatePulseCards, exportOptions],
  );

  return (
    <div>
      <Switch
        checked={includePdf}
        onChange={(e) => onToggleIncludePdf(e.target.checked)}
        disabled={!canAttachFiles}
        mb="lg"
        classNames={{
          body: S.AttachmentSwitchBody,
          input: S.AttachmentSwitchInput,
        }}
        label={<Text fw="bold">{t`Attach a PDF of the dashboard`}</Text>}
        labelPosition="left"
      />
      <Tooltip label={disabledReason} disabled={!disabledReason}>
        <Box>
          <Switch
            label={
              <Text
                fw="bold"
                c={disabledReason ? "text-secondary" : "text-primary"}
              >{t`Attach CSV/XLSX with results`}</Text>
            }
            aria-label={t`Attach results`}
            checked={isEnabled && canAttachFiles}
            onChange={(e) => toggleAttach(e.target.checked)}
            disabled={!canAttachFiles}
            labelPosition="left"
            classNames={{
              body: S.AttachmentSwitchBody,
              input: S.AttachmentSwitchInput,
            }}
            mb="lg"
          />
        </Box>
      </Tooltip>
      {(includePdf || isEnabled) && canAttachFiles && (
        <Switch
          label={
            <Group gap={0}>
              <Text fw="bold">{t`Send only attachments (no charts)`}</Text>
              <Icon
                name="info"
                c="text-secondary"
                ml="0.5rem"
                size={12}
                tooltip={t`When enabled, only file attachments will be sent (no email content).`}
              />
            </Group>
          }
          aria-label={t`Send only attachments`}
          checked={isAttachmentOnly}
          onChange={(e) => onToggleAttachmentOnly(e.target.checked)}
          labelPosition="left"
          classNames={{
            body: S.AttachmentSwitchBody,
            input: S.AttachmentSwitchInput,
          }}
        />
      )}
      {isEnabled && canAttachFiles && (
        <div>
          <Box py="1rem">
            <ExportSettingsWidget
              selectedFormat={selectedAttachmentType}
              formats={["csv", "xlsx"]}
              isFormattingEnabled={isFormattingEnabled}
              isPivotingEnabled={isPivotingEnabled}
              canConfigureFormatting={selectedAttachmentType === "csv"}
              canConfigurePivoting={canConfigurePivoting}
              onChangeFormat={setAttachmentType}
              onToggleFormatting={onToggleFormatting}
              onTogglePivoting={onTogglePivoting}
            />
          </Box>
          <div
            className={cx(
              CS.pt1,
              CS.pb2,
              CS.flex,
              CS.justifyBetween,
              CS.alignCenter,
            )}
          >
            <ul className={CS.full}>
              <li
                className={cx(
                  CS.mb2,
                  CS.pb1,
                  CS.flex,
                  CS.alignCenter,
                  CS.cursorPointer,
                  CS.borderBottom,
                )}
              >
                <Checkbox
                  variant="stacked"
                  label={t`Questions to attach`}
                  checked={areAllSelected}
                  indeterminate={areOnlySomeSelected}
                  onChange={onToggleAll}
                />
              </li>
              {cards.map((card) => (
                <li key={getCardIdPair(card)}>
                  <Checkbox
                    mb="1rem"
                    mr="0.5rem"
                    checked={selectedCardIds.has(getCardIdPair(card))}
                    label={card.name}
                    onChange={() => {
                      onToggleCard(card);
                    }}
                  />
                </li>
              ))}
            </ul>
          </div>
        </div>
      )}
    </div>
  );
}

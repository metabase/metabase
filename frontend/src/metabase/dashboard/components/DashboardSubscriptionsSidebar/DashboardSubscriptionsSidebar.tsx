/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";

import {
  skipToken,
  useListDashboardNotificationsQuery,
  userApi,
} from "metabase/api";
import { runRtkEndpoint } from "metabase/api/utils/run-rtk-endpoint";
import { useSetArchive } from "metabase/archive/hooks";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Sidebar } from "metabase/common/components/Sidebar";
import { getUser, getUserIsAdmin } from "metabase/current-user";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import {
  type DashboardNotificationDraft,
  type DashboardSubscriptionDraft,
  getDashboardNotificationUpdate,
  getHandlerChannelType,
  getNewSubscriptionDraft,
  getSaveRequest,
  getSubscriptionCards,
  getSubscriptionDraft,
  getTestSendRequest,
  withPickedRecipients,
  withSavedSlackRecipientIds,
} from "metabase/notifications/dashboard-subscription";
import {
  cancelEditingPulse,
  fetchPulseFormInput,
  saveEditingPulse,
  testPulse,
  updateEditingPulse,
} from "metabase/notifications/pulse/actions";
import {
  getEditingPulse,
  getPulseFormInput,
} from "metabase/notifications/pulse/selectors";
import type { RecipientPickerValue } from "metabase/pulse";
import { connect, useDispatch, useSelector } from "metabase/redux";
import type { State } from "metabase/redux/store";
import type { UiParameter } from "metabase-lib/v1/parameters/types";
import type {
  ChannelApiResponse,
  ChannelSpec,
  ChannelType,
  CreateDashboardNotificationRequest,
  Dashboard,
  DashboardNotification,
  DashboardNotificationHandler,
  NotificationDashboardHandlerEmail,
  NotificationHandlerSlack,
  ScheduleSettings,
  SendNotificationResponse,
  SubscriptionSupportingCard,
  UpdateDashboardNotificationRequest,
  User,
} from "metabase-types/api";

import { useDashboardContext } from "../../context";

import {
  AddEditEmailSidebar,
  AddEditSlackSidebar,
} from "./AddEditSidebar/AddEditSidebar";
import { NewPulseSidebar } from "./NewPulseSidebar";
import { PulsesListSidebar } from "./PulsesListSidebar";
import { getSupportedCardsForSubscriptions } from "./get-supported-cards-for-subscriptions";

const EDITING_MODES = {
  ADD_EMAIL: "add-edit-email",
  ADD_SLACK: "add-edit-slack",
  NEW_PULSE: "new-pulse",
  LIST_PULSES_OR_NEW_PULSE: "list-pulses-or-new-pulse",
} as const;

type EditingMode = (typeof EDITING_MODES)[keyof typeof EDITING_MODES];

const CHANNEL_TYPES = {
  EMAIL: "email",
  SLACK: "slack",
} as const;

const mapStateToProps = (state: State) => ({
  isAdmin: getUserIsAdmin(state),
  pulse: getEditingPulse(state),
  // Unjustified type cast. FIXME
  formInput: getPulseFormInput(state) as ChannelApiResponse,
  user: getUser(state),
});

const mapDispatchToProps = {
  updateEditingPulse,
  saveEditingPulse,
  cancelEditingPulse,
  fetchPulseFormInput,
  testPulse,
};

function shouldDisplayNewPulse(
  editingMode: EditingMode,
  pulses?: DashboardNotification[],
): boolean {
  if (editingMode === EDITING_MODES.NEW_PULSE) {
    return true;
  }

  if (
    editingMode === EDITING_MODES.LIST_PULSES_OR_NEW_PULSE &&
    pulses?.length === 0
  ) {
    return true;
  }

  return false;
}

/** The edited handler: a saved one by its id, one of an unsaved draft by its index. */
type EditedHandlerKey = { id: number } | { index: number };

const NEW_DRAFT_HANDLER_KEY: EditedHandlerKey = { index: 0 };

/** The edited handler when it is of the channel, with its index in the draft. */
function findEditedHandler<T extends DashboardNotificationHandler>(
  pulse: DashboardSubscriptionDraft,
  key: EditedHandlerKey,
  isOfChannel: (handler: DashboardNotificationHandler) => handler is T,
): [T, number] | null {
  const { handlers } = pulse.notification;
  const index =
    "id" in key
      ? handlers.findIndex((handler) => handler.id === key.id)
      : key.index;
  const handler = handlers[index];
  return handler != null && isOfChannel(handler) ? [handler, index] : null;
}

const isEmailHandler = (
  handler: DashboardNotificationHandler,
): handler is NotificationDashboardHandlerEmail =>
  handler.channel_type === "channel/email";

const isSlackHandler = (
  handler: DashboardNotificationHandler,
): handler is NotificationHandlerSlack =>
  handler.channel_type === "channel/slack";

interface DashboardSubscriptionsSidebarInnerProps {
  dashboard: Dashboard;
  fetchPulseFormInput: () => void;
  formInput: ChannelApiResponse;
  initialCollectionId?: number;
  isAdmin?: boolean;
  pulse: DashboardSubscriptionDraft | null;
  saveEditingPulse: (
    request:
      | CreateDashboardNotificationRequest
      | UpdateDashboardNotificationRequest,
  ) => Promise<unknown>;
  testPulse: (
    request: CreateDashboardNotificationRequest,
  ) => Promise<{ payload: SendNotificationResponse }>;
  updateEditingPulse: (pulse: DashboardSubscriptionDraft) => void;
  cancelEditingPulse: () => void;
  notifications?: DashboardNotification[];
  onCancel: () => void;
  params?: Record<string, string>;
  loading?: boolean;
}

function DashboardSubscriptionsSidebarInner({
  dashboard,
  fetchPulseFormInput: fetchFormInput,
  formInput,
  isAdmin,
  pulse,
  saveEditingPulse: saveEditing,
  testPulse: testPulseFn,
  updateEditingPulse: updateEditing,
  cancelEditingPulse: cancelEditing,
  notifications,
  onCancel,
  loading: isSubscriptionListLoading,
}: DashboardSubscriptionsSidebarInnerProps) {
  const dispatch = useDispatch();
  const archive = useSetArchive();
  const [editingMode, setEditingMode] = useState<EditingMode>(
    EDITING_MODES.LIST_PULSES_OR_NEW_PULSE,
  );
  const [returnMode, setReturnMode] = useState<EditingMode[]>([]);
  const [editedHandlerKey, setEditedHandlerKey] = useState<EditedHandlerKey>(
    NEW_DRAFT_HANDLER_KEY,
  );
  const [isSaving, setIsSaving] = useState(false);
  const [users, setUsers] = useState<User[] | undefined>(undefined);

  // the list waits for the users, which it shows as recipients
  const pulses = useMemo(
    () => (notifications && users ? notifications : undefined),
    [notifications, users],
  );

  const dashboardCards = useMemo(
    () => getSupportedCardsForSubscriptions(dashboard),
    [dashboard],
  );

  const savedNotification = notifications?.find(
    (notification) => notification.id === pulse?.notification.id,
  );

  const prevPulsesRef = useRef(pulses);
  const pulseRef = useRef(pulse);
  pulseRef.current = pulse;

  const setPulse = useCallback(
    (p: DashboardSubscriptionDraft) => {
      updateEditing(p);
    },
    [updateEditing],
  );

  // the draft as it is now, for callbacks that edit it
  const updatePulse = useCallback(
    (update: (p: DashboardSubscriptionDraft) => DashboardSubscriptionDraft) => {
      const p = pulseRef.current;
      if (p != null) {
        setPulse(update(p));
      }
    },
    [setPulse],
  );

  const setPulseWithChannel = useCallback(
    (type: ChannelType) => {
      const channelSpec = formInput.channels[type];
      if (!channelSpec) {
        return;
      }

      setPulse(getNewSubscriptionDraft(dashboard.id, channelSpec));
      setEditedHandlerKey(NEW_DRAFT_HANDLER_KEY);
    },
    [dashboard.id, formInput, setPulse],
  );

  // componentDidMount
  useEffect(() => {
    fetchFormInput();

    async function fetchUsers() {
      if (isEmbeddingSdk()) {
        // We don't need the the list of users in modular embedding/SDK context because we will hard code the recipient to the logged in user.
        setUsers([]);
      } else {
        const { data } = await runRtkEndpoint(
          undefined,
          dispatch,
          userApi.endpoints.listUserRecipients,
        );
        setUsers(data);
      }
    }
    fetchUsers();
  }, []); // eslint-disable-line react-hooks/exhaustive-deps

  // componentDidUpdate - SDK forwarding
  useEffect(() => {
    /**
     * (EMB-976): In modular embedding/modular embedding SDK context we need to avoid showing the NEW_PULSE view
     * (the view that lets users select * between Email and Slack options) because we only allow email subscriptions there.
     *
     * And it's guaranteed that email would already be set up in modular embedding/SDK context.
     * Otherwise, we won't show the subscription button to open this sidebar
     * in the first place.
     */
    if (
      isEmbeddingSdk() &&
      shouldDisplayNewPulse(editingMode, pulses) &&
      /**
       * Ensure we don't prematurely switch to ADD_EMAIL while the pulse list is loading.
       * When loading completes, shouldDisplayNewPulse() will correctly return false if the list is empty.
       */
      !isSubscriptionListLoading
    ) {
      setEditingMode(EDITING_MODES.ADD_EMAIL);
      setPulseWithChannel(CHANNEL_TYPES.EMAIL);
    }
  }, [editingMode, pulses, isSubscriptionListLoading, setPulseWithChannel]);

  // componentDidUpdate - non-admin forwarding
  useEffect(() => {
    if (isAdmin) {
      return;
    }

    const prevPulses = prevPulsesRef.current;
    prevPulsesRef.current = pulses;

    // prevent forwarding to add-pulse editingMode after creating a new pulse
    // when none existed previously
    if (pulses && pulses.length > 0 && prevPulses?.length === 0) {
      setEditingMode(EDITING_MODES.LIST_PULSES_OR_NEW_PULSE);
      setReturnMode([]);
      return;
    }

    const isEditingModeForwardable = shouldDisplayNewPulse(editingMode, pulses);

    if (isEditingModeForwardable) {
      const emailConfigured = formInput?.channels?.email?.configured || false;
      const slackConfigured = formInput?.channels?.slack?.configured || false;

      const shouldForwardToAddEmail = emailConfigured && !slackConfigured;
      const shouldForwardToAddSlack = slackConfigured && !emailConfigured;

      if (shouldForwardToAddEmail) {
        setEditingMode(EDITING_MODES.ADD_EMAIL);
        setPulseWithChannel(CHANNEL_TYPES.EMAIL);
        return;
      }

      if (shouldForwardToAddSlack) {
        setEditingMode(EDITING_MODES.ADD_SLACK);
        setPulseWithChannel(CHANNEL_TYPES.SLACK);
        return;
      }
    }
  }, [isAdmin, editingMode, formInput, pulses, setPulseWithChannel]);

  const onHandlerChange = useCallback(
    (
      index: number,
      update: (
        handler: DashboardNotificationHandler,
      ) => DashboardNotificationHandler,
    ) =>
      updatePulse((p) => ({
        ...p,
        notification: {
          ...p.notification,
          handlers: p.notification.handlers.map((handler, handlerIndex) =>
            handlerIndex === index ? update(handler) : handler,
          ),
        },
      })),
    [updatePulse],
  );

  // a notification has one schedule, shared by every handler; an edited
  // schedule replaces the saved cron
  const onScheduleChange = useCallback(
    (schedule: ScheduleSettings) =>
      updatePulse((p) => ({ ...p, schedule, cron_schedule: undefined })),
    [updatePulse],
  );

  const setNotification = useCallback(
    (notification: DashboardNotificationDraft) =>
      updatePulse((p) => ({ ...p, notification })),
    [updatePulse],
  );

  const toggleSkipIfEmpty = useCallback(
    () =>
      updatePulse((p) => ({
        ...p,
        notification: {
          ...p.notification,
          payload: {
            ...p.notification.payload,
            skip_if_empty: !p.notification.payload.skip_if_empty,
          },
        },
      })),
    [updatePulse],
  );

  const setPulseParameters = useCallback(
    (parameters: UiParameter[]) =>
      updatePulse((p) => ({
        ...p,
        notification: {
          ...p.notification,
          payload: { ...p.notification.payload, parameters },
        },
      })),
    [updatePulse],
  );

  const handleSave = useCallback(async () => {
    if (isSaving || pulse == null) {
      return;
    }

    try {
      setIsSaving(true);
      await saveEditing(
        getSaveRequest(pulse, {
          dashboardCards,
          channelSpecs: formInput.channels,
        }),
      );
      setEditingMode(EDITING_MODES.LIST_PULSES_OR_NEW_PULSE);
      setReturnMode([]);
    } finally {
      setIsSaving(false);
    }
  }, [isSaving, pulse, dashboardCards, formInput, saveEditing]);

  const handleTestPulse = useCallback(
    (handler: DashboardNotificationHandler) => {
      const p = pulseRef.current;
      return p != null
        ? testPulseFn(getTestSendRequest(p, handler, dashboardCards)).then(
            ({ payload }) => payload,
          )
        : Promise.resolve(undefined);
    },
    [testPulseFn, dashboardCards],
  );

  const createSubscription = useCallback(() => {
    setReturnMode((prev) => [...prev, editingMode]);
    setEditingMode(EDITING_MODES.NEW_PULSE);
  }, [editingMode]);

  const editPulse = useCallback(
    (
      notification: DashboardNotification,
      handler: DashboardNotificationHandler,
    ) => {
      setPulse(getSubscriptionDraft(notification));
      setEditedHandlerKey(
        handler.id != null
          ? { id: handler.id }
          : { index: notification.handlers.indexOf(handler) },
      );
      const editingModeMap: Partial<Record<ChannelType, EditingMode>> = {
        [CHANNEL_TYPES.EMAIL]: EDITING_MODES.ADD_EMAIL,
        [CHANNEL_TYPES.SLACK]: EDITING_MODES.ADD_SLACK,
      };
      setReturnMode((prev) => [
        ...prev,
        editingMode || EDITING_MODES.LIST_PULSES_OR_NEW_PULSE,
      ]);
      setEditingMode(
        editingModeMap[getHandlerChannelType(handler)] ??
          EDITING_MODES.LIST_PULSES_OR_NEW_PULSE,
      );
    },
    [editingMode, setPulse],
  );

  const handleArchive = useCallback(async () => {
    if (savedNotification != null) {
      await archive(
        {
          id: savedNotification.id,
          model: "dashboard-notification",
          notification: getDashboardNotificationUpdate(savedNotification),
        },
        true,
      );
    }

    if (isEmbeddingSdk() && pulses?.length === 1) {
      onCancel();
    } else {
      setEditingMode(EDITING_MODES.LIST_PULSES_OR_NEW_PULSE);
      setReturnMode([]);
    }
  }, [savedNotification, pulses, archive, onCancel]);

  // Because you can navigate down the sidebar, we need to wrap
  // onCancel from props and either call that or reset back a screen
  const handleCancel = useCallback(() => {
    if (returnMode.length) {
      // set the current mode back to what it should be
      setEditingMode(returnMode[returnMode.length - 1]);
      setReturnMode(returnMode.slice(0, -1));
    } else {
      onCancel();
    }
    cancelEditing();
  }, [returnMode, onCancel, cancelEditing]);

  const isLoading = !pulses || !users || !formInput?.channels;

  if (isLoading) {
    return (
      <Sidebar>
        <LoadingAndErrorWrapper loading />
      </Sidebar>
    );
  }

  if (
    editingMode === EDITING_MODES.LIST_PULSES_OR_NEW_PULSE &&
    pulses.length > 0
  ) {
    return (
      <PulsesListSidebar
        pulses={pulses}
        users={users}
        formInput={formInput}
        createSubscription={createSubscription}
        onCancel={handleCancel}
        editPulse={editPulse}
      />
    );
  }

  if (editingMode === EDITING_MODES.ADD_EMAIL && pulse != null) {
    const editedHandler = findEditedHandler(
      pulse,
      editedHandlerKey,
      isEmailHandler,
    );
    // protection from a failure where the handlers aren't loaded yet
    if (editedHandler == null) {
      return <Sidebar>{null}</Sidebar>;
    }

    const [handler, index] = editedHandler;
    const channelSpec = formInput.channels.email;

    return (
      <AddEditEmailSidebarWithHooks
        index={index}
        pulse={pulse}
        formInput={formInput}
        handler={handler}
        channelSpec={channelSpec}
        cards={getSubscriptionCards(
          dashboardCards,
          pulse.notification.payload.dashboard_subscription_dashcards,
        )}
        handleSave={handleSave}
        onCancel={handleCancel}
        onHandlerChange={onHandlerChange}
        onScheduleChange={onScheduleChange}
        testPulse={handleTestPulse}
        toggleSkipIfEmpty={toggleSkipIfEmpty}
        setNotification={setNotification}
        users={users}
        handleArchive={handleArchive}
        dashboard={dashboard}
        setPulseParameters={setPulseParameters}
      />
    );
  }

  if (editingMode === EDITING_MODES.ADD_SLACK && pulse != null) {
    const editedHandler = findEditedHandler(
      pulse,
      editedHandlerKey,
      isSlackHandler,
    );
    const channelSpec = formInput.channels.slack;

    // protection from a failure where the handlers aren't loaded yet
    if (editedHandler == null || !channelSpec) {
      return <Sidebar>{null}</Sidebar>;
    }

    const [handler, index] = editedHandler;
    const savedHandler = savedNotification?.handlers.find(
      ({ id }) => handler.id != null && id === handler.id,
    );

    return (
      <AddEditSlackSidebar
        pulse={pulse}
        formInput={formInput}
        handler={handler}
        channelSpec={channelSpec}
        cards={getSubscriptionCards(
          dashboardCards,
          pulse.notification.payload.dashboard_subscription_dashcards,
        )}
        handleSave={handleSave}
        onCancel={handleCancel}
        onHandlerChange={(newHandler) =>
          onHandlerChange(index, () =>
            withSavedSlackRecipientIds(newHandler, savedHandler),
          )
        }
        onScheduleChange={onScheduleChange}
        testPulse={() => handleTestPulse(handler)}
        toggleSkipIfEmpty={toggleSkipIfEmpty}
        handleArchive={handleArchive}
        dashboard={dashboard}
        setPulseParameters={setPulseParameters}
      />
    );
  }

  if (shouldDisplayNewPulse(editingMode, pulses) && !isEmbeddingSdk()) {
    const emailConfigured = formInput?.channels?.email?.configured || false;
    const slackConfigured = formInput?.channels?.slack?.configured || false;

    return (
      <NewPulseSidebar
        onCancel={handleCancel}
        emailConfigured={emailConfigured}
        slackConfigured={slackConfigured}
        onNewEmailPulse={() => {
          if (emailConfigured) {
            setReturnMode((prev) => [...prev, editingMode]);
            setEditingMode(EDITING_MODES.ADD_EMAIL);
            setPulseWithChannel(CHANNEL_TYPES.EMAIL);
          }
        }}
        onNewSlackPulse={() => {
          if (slackConfigured) {
            setReturnMode((prev) => [...prev, editingMode]);
            setEditingMode(EDITING_MODES.ADD_SLACK);
            setPulseWithChannel(CHANNEL_TYPES.SLACK);
          }
        }}
      />
    );
  }

  return <Sidebar>{null}</Sidebar>;
}

interface AddEditEmailSidebarWithHooksProps {
  index: number;
  pulse: DashboardSubscriptionDraft;
  formInput: ChannelApiResponse;
  handler: NotificationDashboardHandlerEmail;
  channelSpec: ChannelSpec | undefined;
  cards: SubscriptionSupportingCard[];
  handleSave: () => void;
  onCancel: () => void;
  onHandlerChange: (
    index: number,
    update: (
      handler: DashboardNotificationHandler,
    ) => DashboardNotificationHandler,
  ) => void;
  onScheduleChange: (schedule: ScheduleSettings) => void;
  testPulse: (
    handler: DashboardNotificationHandler,
  ) => Promise<SendNotificationResponse | undefined>;
  toggleSkipIfEmpty: () => void;
  setNotification: (notification: DashboardNotificationDraft) => void;
  users: User[];
  handleArchive: () => void;
  dashboard: Dashboard;
  setPulseParameters: (parameters: UiParameter[]) => void;
}

function AddEditEmailSidebarWithHooks({
  index,
  pulse,
  formInput,
  handler,
  channelSpec,
  cards,
  handleSave,
  onCancel,
  onHandlerChange,
  onScheduleChange,
  testPulse: testPulseFn,
  toggleSkipIfEmpty,
  setNotification,
  users,
  handleArchive,
  dashboard,
  setPulseParameters,
}: AddEditEmailSidebarWithHooksProps) {
  /**
   * Memoized because it's used in `AddEditEmailSidebar.tsx` as a dependency
   */
  const handleRecipientsChange = useCallback(
    (recipients: RecipientPickerValue[]) =>
      onHandlerChange(index, (handler) =>
        isEmailHandler(handler)
          ? withPickedRecipients(handler, recipients)
          : handler,
      ),
    [index, onHandlerChange],
  );

  if (!channelSpec) {
    return <Sidebar>{null}</Sidebar>;
  }

  return (
    <AddEditEmailSidebar
      pulse={pulse}
      formInput={formInput}
      handler={handler}
      channelSpec={channelSpec}
      cards={cards}
      handleSave={handleSave}
      onCancel={onCancel}
      onHandlerChange={(newHandler) => onHandlerChange(index, () => newHandler)}
      onRecipientsChange={handleRecipientsChange}
      onScheduleChange={onScheduleChange}
      testPulse={() => testPulseFn(handler)}
      toggleSkipIfEmpty={toggleSkipIfEmpty}
      setNotification={setNotification}
      users={users}
      handleArchive={handleArchive}
      dashboard={dashboard}
      setPulseParameters={setPulseParameters}
    />
  );
}

const DashboardSubscriptionsSidebarConnected = connect(
  mapStateToProps,
  mapDispatchToProps,
)(DashboardSubscriptionsSidebarInner);

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default function DashboardSubscriptionsSidebar() {
  const { dashboard, setSharing } = useDashboardContext();
  const user = useSelector(getUser);
  const isAdmin = useSelector(getUserIsAdmin);

  const { data: notifications, isFetching: isSubscriptionListLoading } =
    useListDashboardNotificationsQuery(
      typeof dashboard?.id === "number"
        ? { dashboard_id: dashboard.id }
        : skipToken,
    );

  // the list holds every subscription the user can read, but the sidebar shows
  // only those they can edit: an admin all of them, others their own
  const editableNotifications = useMemo(
    () =>
      notifications?.filter(
        (notification) => isAdmin || notification.creator_id === user?.id,
      ),
    [notifications, isAdmin, user?.id],
  );

  if (!dashboard) {
    return null;
  }

  return (
    <DashboardSubscriptionsSidebarConnected
      dashboard={dashboard}
      notifications={editableNotifications}
      loading={isSubscriptionListLoading}
      onCancel={() => setSharing(false)}
    />
  );
}

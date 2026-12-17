import { createAction } from "redux-actions";
import { t } from "ttag";

import { notificationApi, subscriptionApi } from "metabase/api";
import { findErrorMessage } from "metabase/api/utils/errors";
import type { DashboardSubscriptionDraft } from "metabase/notifications/dashboard-subscription";
import { createThunkAction } from "metabase/redux";
import { addUndo } from "metabase/redux/undo";
import type {
  ChannelApiResponse,
  CreateDashboardNotificationRequest,
  UpdateDashboardNotificationRequest,
} from "metabase-types/api";

import { getEditingPulse } from "./selectors";

export const SET_EDITING_PULSE = "SET_EDITING_PULSE";
export const UPDATE_EDITING_PULSE = "UPDATE_EDITING_PULSE";
export const SAVE_EDITING_PULSE = "SAVE_EDITING_PULSE";
export const CANCEL_EDITING_PULSE = "CANCEL_EDITING_PULSE";
export const TEST_PULSE = "TEST_PULSE";

export const FETCH_PULSE_FORM_INPUT = "FETCH_PULSE_FORM_INPUT";

export const FETCH_PULSE_LIST_BY_DASHBOARD_ID =
  "FETCH_PULSE_LIST_BY_DASHBOARD_ID";

export const updateEditingPulse =
  createAction<DashboardSubscriptionDraft>(UPDATE_EDITING_PULSE);
export const cancelEditingPulse = createAction(CANCEL_EDITING_PULSE);

/**
 * Saves the editing subscription with `request`: an update when it has an id,
 * a creation otherwise. Shows a toast and rethrows when the save fails.
 */
export const saveEditingPulse = createThunkAction(
  SAVE_EDITING_PULSE,
  function (
    request:
      | CreateDashboardNotificationRequest
      | UpdateDashboardNotificationRequest,
  ) {
    return async function (
      dispatch,
      getState,
    ): Promise<DashboardSubscriptionDraft | null> {
      const editingPulse = getEditingPulse(getState());
      const isEdit = "id" in request;

      try {
        const saved = isEdit
          ? await dispatch(
              notificationApi.endpoints.updateNotification.initiate(request),
            ).unwrap()
          : await dispatch(
              notificationApi.endpoints.createNotification.initiate(request),
            ).unwrap();
        return editingPulse != null
          ? {
              ...editingPulse,
              notification: { ...editingPulse.notification, id: saved.id },
            }
          : null;
      } catch (error) {
        const errorMessage =
          findErrorMessage(error) ??
          t`Something went wrong while saving your subscription`;

        dispatch(
          addUndo({
            variant: "negative",
            message: isEdit
              ? t`Cannot edit subscription. ${errorMessage} Please contact your administrator.`
              : t`Cannot create subscription. ${errorMessage} Please contact your administrator.`,
          }),
        );

        throw error;
      }
    };
  },
);

/** Sends the subscription of `request` once, unsaved. */
export const testPulse = createThunkAction(
  TEST_PULSE,
  function (request: CreateDashboardNotificationRequest) {
    return async function (dispatch) {
      return await dispatch(
        notificationApi.endpoints.sendUnsavedNotification.initiate(request),
      ).unwrap();
    };
  },
);

export const fetchPulseFormInput = createThunkAction(
  FETCH_PULSE_FORM_INPUT,
  function () {
    return async function (dispatch): Promise<ChannelApiResponse | undefined> {
      try {
        return await dispatch(
          subscriptionApi.endpoints.getChannelInfo.initiate(),
        ).unwrap();
      } catch {
        // This request is expected to fail when the user lacks
        // "Subscriptions and Alerts" permissions. Swallow the error
        // so it doesn't surface as an unhandled rejection (EMB-967).
        return undefined;
      }
    };
  },
);

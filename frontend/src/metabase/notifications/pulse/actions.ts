import { createAction } from "redux-actions";
import { t } from "ttag";

import { notificationApi, subscriptionApi } from "metabase/api";
import { findErrorMessage } from "metabase/api/utils/errors";
import { createThunkAction } from "metabase/redux";
import { addUndo } from "metabase/redux/undo";
import type {
  ChannelApiResponse,
  DashboardId,
  DashboardNotification,
  DashboardSubscription,
  DraftDashboardSubscription,
} from "metabase-types/api";

import {
  getCreateDashboardNotificationRequest,
  getUpdateDashboardNotificationRequest,
} from "./dashboard-notification";
import { getEditingPulse } from "./selectors";

export const SET_EDITING_PULSE = "SET_EDITING_PULSE";
export const UPDATE_EDITING_PULSE = "UPDATE_EDITING_PULSE";
export const SAVE_EDITING_PULSE = "SAVE_EDITING_PULSE";
export const CANCEL_EDITING_PULSE = "CANCEL_EDITING_PULSE";
export const TEST_PULSE = "TEST_PULSE";

export const FETCH_PULSE_FORM_INPUT = "FETCH_PULSE_FORM_INPUT";

export const FETCH_PULSE_LIST_BY_DASHBOARD_ID =
  "FETCH_PULSE_LIST_BY_DASHBOARD_ID";

export const updateEditingPulse = createAction<
  DashboardSubscription | DraftDashboardSubscription
>(UPDATE_EDITING_PULSE);
export const cancelEditingPulse = createAction(CANCEL_EDITING_PULSE);

type SaveEditingPulseOpts = {
  dashboardId: DashboardId;
  notification?: DashboardNotification;
};

/**
 * Saves the editing subscription as a dashboard notification: over
 * `notification` when given, as a new one otherwise. Shows a toast and
 * rethrows when the save fails.
 */
export const saveEditingPulse = createThunkAction(
  SAVE_EDITING_PULSE,
  function ({ dashboardId, notification }: SaveEditingPulseOpts) {
    return async function (
      dispatch,
      getState,
    ): Promise<DraftDashboardSubscription> {
      const editingPulse = getEditingPulse(getState());
      const isEdit = notification != null;

      try {
        const saved = isEdit
          ? await dispatch(
              notificationApi.endpoints.updateNotification.initiate(
                getUpdateDashboardNotificationRequest(
                  editingPulse,
                  notification,
                ),
              ),
            ).unwrap()
          : await dispatch(
              notificationApi.endpoints.createNotification.initiate(
                getCreateDashboardNotificationRequest(
                  editingPulse,
                  dashboardId,
                ),
              ),
            ).unwrap();
        return { ...editingPulse, id: saved.id };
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

/** Sends the subscription once, unsaved, as a notification of the dashboard `dashboardId`. */
export const testPulse = createThunkAction(
  TEST_PULSE,
  function (
    pulse: DashboardSubscription | DraftDashboardSubscription,
    dashboardId: DashboardId,
  ) {
    return async function (dispatch) {
      return await dispatch(
        notificationApi.endpoints.sendUnsavedNotification.initiate(
          getCreateDashboardNotificationRequest(pulse, dashboardId),
        ),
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

import { handleActions } from "redux-actions";

import type { DashboardSubscriptionDraft } from "metabase/notifications/dashboard-subscription";
import type { ChannelApiResponse } from "metabase-types/api";

import {
  CANCEL_EDITING_PULSE,
  FETCH_PULSE_FORM_INPUT,
  SAVE_EDITING_PULSE,
  SET_EDITING_PULSE,
  UPDATE_EDITING_PULSE,
} from "./actions";

export const editingPulse = handleActions<
  DashboardSubscriptionDraft | null,
  DashboardSubscriptionDraft | null
>(
  {
    [SET_EDITING_PULSE]: {
      next: (_state, { payload }) => payload,
    },
    [UPDATE_EDITING_PULSE]: {
      next: (_state, { payload }) => payload,
    },
    [SAVE_EDITING_PULSE]: {
      next: (_state, { payload }) => payload,
    },
    [CANCEL_EDITING_PULSE]: {
      next: () => null,
    },
  },
  null,
);

export const formInput = handleActions(
  {
    [FETCH_PULSE_FORM_INPUT]: {
      next: (
        _state: ChannelApiResponse,
        { payload }: { payload: ChannelApiResponse },
      ) => payload,
    },
  },
  // Unjustified type cast. FIXME
  {} as ChannelApiResponse,
);

import type { DashboardSubscriptionDraft } from "metabase/notifications/dashboard-subscription";
import type { State } from "metabase/redux/store";
import type { ChannelApiResponse } from "metabase-types/api";

export const getEditingPulse = (
  state: State,
): DashboardSubscriptionDraft | null => state.pulse.editingPulse;

export const getPulseFormInput = (
  state: State,
): ChannelApiResponse | undefined => state.pulse?.formInput;

import type { DashboardSubscriptionDraft } from "metabase/notifications/dashboard-subscription";
import type {
  ChannelApiResponse,
  DashboardSubscription,
} from "metabase-types/api";

export interface PulseState {
  editingPulse: DashboardSubscriptionDraft | null;
  formInput: ChannelApiResponse;
  pulseList: DashboardSubscription[];
}

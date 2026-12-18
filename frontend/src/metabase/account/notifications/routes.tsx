import { modalRoute } from "metabase/common/components/ModalRoute";
import { Route } from "metabase/router";

import { HelpModal } from "./components/HelpModal";
import { DeleteAlertModal } from "./containers/ArchiveAlertModal";
import { NotificationsApp } from "./containers/NotificationsApp";
import { UnsubscribeAlertModal } from "./containers/UnsubscribeAlertModal";

export function getNotificationRoutes() {
  return (
    <Route path="notifications" element={<NotificationsApp />}>
      {modalRoute("help", HelpModal)}
      {modalRoute("alert/:alertId/archive", DeleteAlertModal)}
      {modalRoute("alert/:alertId/unsubscribe", UnsubscribeAlertModal)}
    </Route>
  );
}

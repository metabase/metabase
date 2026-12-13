import { useDisclosure } from "@mantine/hooks";

import { NewDashboardModal } from "metabase/common/CreateDashboard/NewDashboardModal";
import { useLocation, useParams } from "metabase/router";

import { useCommandPaletteBasicActions } from "../hooks/useCommandPaletteBasicActions";

type PaletteModalsProps = {
  isLoggedIn: boolean;
};

export function PaletteModals({ isLoggedIn }: PaletteModalsProps) {
  const location = useLocation();
  const params = useParams();
  const [isDashboardOpen, { open: openDashboard, close: closeDashboard }] =
    useDisclosure();

  useCommandPaletteBasicActions({
    location,
    params,
    isLoggedIn,
    onCreateDashboard: openDashboard,
  });

  return isDashboardOpen ? (
    <NewDashboardModal onClose={closeDashboard} />
  ) : null;
}

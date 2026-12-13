import { useDidUpdate, useDisclosure } from "@mantine/hooks";

import { NewDashboardModal } from "metabase/common/CreateDashboard/NewDashboardModal";
import { ErrorDiagnosticModalWrapper } from "metabase/common/components/ErrorPages";
import { trackErrorDiagnosticModalOpened } from "metabase/common/components/ErrorPages/analytics";
import { useLocation, useParams } from "metabase/router";

import { useCommandPaletteBasicActions } from "../hooks/useCommandPaletteBasicActions";
import { useRegisterShortcut } from "../hooks/useRegisterShortcut";

import { PaletteShortcutsModal } from "./PaletteShortcutsModal/PaletteShortcutsModal";

type PaletteModalsProps = {
  isLoggedIn: boolean;
};

export function PaletteModals({ isLoggedIn }: PaletteModalsProps) {
  const location = useLocation();
  const params = useParams();
  const [isDashboardOpen, { open: openDashboard, close: closeDashboard }] =
    useDisclosure();
  const [
    isDiagnosticsOpen,
    { open: openDiagnostics, close: closeDiagnostics },
  ] = useDisclosure();
  const [isShortcutsOpen, { toggle: toggleShortcuts, close: closeShortcuts }] =
    useDisclosure();

  useDidUpdate(() => {
    closeDashboard();
    closeDiagnostics();
    closeShortcuts();
  }, [location.pathname]);

  const handleDiagnosticsOpen = () => {
    trackErrorDiagnosticModalOpened("command-palette");
    openDiagnostics();
  };

  useCommandPaletteBasicActions({
    location,
    params,
    isLoggedIn,
    onCreateDashboard: openDashboard,
    onOpenDiagnostics: handleDiagnosticsOpen,
  });
  useRegisterShortcut([{ id: "shortcuts-modal", perform: toggleShortcuts }]);

  return (
    <>
      {isDashboardOpen && <NewDashboardModal onClose={closeDashboard} />}
      {isDiagnosticsOpen && (
        <ErrorDiagnosticModalWrapper isModalOpen onClose={closeDiagnostics} />
      )}
      {isShortcutsOpen && (
        <PaletteShortcutsModal open onClose={closeShortcuts} />
      )}
    </>
  );
}

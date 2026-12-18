import { useRegisterShortcut } from "metabase/palette/hooks/useRegisterShortcut";
import type { AdminPath } from "metabase/redux/store";
import { useNavigate } from "metabase/router";

type UseAdminNavbarShortcutsOpts = {
  adminPaths: AdminPath[];
};

export function useAdminNavbarShortcuts({
  adminPaths,
}: UseAdminNavbarShortcutsOpts) {
  const navigate = useNavigate();

  useRegisterShortcut([
    {
      id: "admin-change-tab",
      perform: (_, event) => {
        if (!event?.key) {
          return;
        }
        const path = adminPaths[parseInt(event.key) - 1]?.path;
        if (path) {
          navigate(path);
        }
      },
    },
  ]);
}

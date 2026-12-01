import { useLocalStorage } from "@mantine/hooks";

import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";

export const DATA_APPS_GUIDE_URL = "/data-apps";

// PROTOTYPE: how many data apps the prototype pretends the instance has.
export const DATA_APP_SIMULATIONS = [
  { id: "real", label: "Real" },
  { id: "none", label: "0 apps" },
  { id: "five", label: "5 apps" },
] as const;

export type DataAppSimulation = (typeof DATA_APP_SIMULATIONS)[number]["id"];

const SIMULATION_STORAGE_KEY = "prototype-data-apps-simulation";
const DEFAULT_SIMULATION: DataAppSimulation = "real";

/** The simulated number of data apps. "real" uses the instance's own data apps. */
export function useSimulatedDataApps() {
  const [storedSimulation, setSimulation] = useLocalStorage<DataAppSimulation>({
    key: SIMULATION_STORAGE_KEY,
    defaultValue: DEFAULT_SIMULATION,
    getInitialValueInEffect: false,
  });
  const simulation = DATA_APP_SIMULATIONS.some(
    ({ id }) => id === storedSimulation,
  )
    ? storedSimulation
    : DEFAULT_SIMULATION;

  return { simulation, setSimulation };
}

// PROTOTYPE: who the prototype pretends is signed in.
export const USER_ROLE_SIMULATIONS = [
  { id: "admin", label: "Admin" },
  { id: "regular", label: "Regular user" },
] as const;

export type UserRoleSimulation = (typeof USER_ROLE_SIMULATIONS)[number]["id"];

const ROLE_STORAGE_KEY = "prototype-data-apps-user-role";
const DEFAULT_ROLE: UserRoleSimulation = "admin";

/** The simulated role of the current user. */
export function useSimulatedUserRole() {
  const [storedRole, setRole] = useLocalStorage<UserRoleSimulation>({
    key: ROLE_STORAGE_KEY,
    defaultValue: DEFAULT_ROLE,
    getInitialValueInEffect: false,
  });
  const role = USER_ROLE_SIMULATIONS.some(({ id }) => id === storedRole)
    ? storedRole
    : DEFAULT_ROLE;

  return { role, setRole };
}

/**
 * Whether the prototype should treat the current user as an admin. The simulation can only take admin away: someone
 * who isn't an admin stays a regular user whatever the picker says.
 */
export function useSimulatedIsAdmin() {
  const isAdmin = useSelector(getUserIsAdmin);
  const { role } = useSimulatedUserRole();

  return isAdmin && role === "admin";
}

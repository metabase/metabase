import type {
  ActionDefinition,
  DefinedAction,
  ImplicitActionDefinition,
  TableActionDefinition,
} from "./types";

/**
 * Defines a data app action: the implicit action of `kind` that `entityId`
 * names, with its `parameters`. The dev preview runs the action from its YAML
 * file in the app's repository, without saving it, and a production build
 * runs the one the instance has.
 */
export function defineAction<
  const TDefinition extends ImplicitActionDefinition,
>(definition: TDefinition): TDefinition & DefinedAction;
/**
 * Defines the action of an app built for Metabase 65 or 66, on a table of its
 * `metabase.schema.ts`. The dev preview runs the action on the table without
 * saving it, and a production build runs the one `entityId` names.
 *
 * @deprecated List the action's `parameters` instead of its `table`.
 * `mb data-app generate-actions` generates these definitions from the app's
 * action files.
 */
export function defineAction<const TDefinition extends TableActionDefinition>(
  definition: TDefinition,
): TDefinition & DefinedAction;
export function defineAction<TDefinition extends ActionDefinition>(
  definition: TDefinition,
): TDefinition & DefinedAction {
  // `DefinedAction` has no runtime member, so the object is returned as is; the
  // cast only adds the mark that a data app's `useAction` requires.
  return definition as TDefinition & DefinedAction;
}

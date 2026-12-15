import type { ActionDefinition, DefinedAction } from "./types";

/**
 * Defines a data app action: the implicit action of `kind` that `entityId`
 * names, with its `parameters`. The dev preview runs the action from its YAML
 * file in the app's repository, without saving it, and a production build
 * runs the one the instance has.
 */
export function defineAction<const TDefinition extends ActionDefinition>(
  definition: TDefinition,
): TDefinition & DefinedAction {
  // `DefinedAction` has no runtime member, so the object is returned as is; the
  // cast only adds the mark that a data app's `useAction` requires.
  return definition as TDefinition & DefinedAction;
}

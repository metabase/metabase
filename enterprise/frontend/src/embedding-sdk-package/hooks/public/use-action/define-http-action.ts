import type { HttpActionDefinition } from "./types";

/** Every key of the object members of the union `TShape`. */
type ObjectKeys<TShape> = TShape extends object ? keyof TShape : never;

/** What the object members of the union `TShape` that have `TKey` hold there. */
type ValueAt<TShape, TKey> = TShape extends object
  ? TKey extends keyof TShape
    ? TShape[TKey]
    : never
  : never;

type ItemOf<TShape> = TShape extends readonly (infer TItem)[] ? TItem : never;

/** The members of the union `TShape` whose `type` takes `TType`. */
type MembersOfType<TShape, TType> = TShape extends { type: infer TMemberType }
  ? TType extends TMemberType
    ? TShape
    : never
  : never;

/** The members of the union `TShape` of `T`'s `type`, or all of them when none is. */
type ShapeOf<TShape, T> = T extends { type: infer TType }
  ? [MembersOfType<TShape, TType>] extends [never]
    ? TShape
    : MembersOfType<TShape, TType>
  : TShape;

type ExactObject<TShape, T> = {
  [TKey in keyof T]: TKey extends ObjectKeys<TShape>
    ? Exact<ValueAt<TShape, TKey>, T[TKey]>
    : never;
};

/**
 * `T` with `never` at each key, at any depth, that `TShape` doesn't have for
 * `T`'s `type`. A generic argument skips TypeScript's check of an object
 * literal's extra keys, which the server refuses.
 */
type Exact<TShape, T> = unknown extends TShape
  ? T
  : T extends readonly unknown[]
    ? { [TIndex in keyof T]: Exact<ItemOf<TShape>, T[TIndex]> }
    : T extends object
      ? ExactObject<ShapeOf<TShape, T>, T>
      : T;

/**
 * Types an HTTP action's definition, the keys of its YAML file, so that the
 * hooks type its parameters and result. Returns the definition as it is: a
 * data app runs the saved action its `entity_id` names, and the dev preview
 * runs the definition itself.
 */
export function defineHttpAction<
  const TDefinition extends HttpActionDefinition,
>(
  definition: TDefinition & Exact<HttpActionDefinition, TDefinition>,
): TDefinition {
  return definition;
}

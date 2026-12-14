# React component and module structure

How to lay out the files of a frontend module, such as `metabase/nav`. `fe-modularization` decides which module owns the code. This file decides where the code lives inside that module.

```
nav/
  constants.ts  hooks.ts  types.ts  utils.ts      used outside nav, or by several nav/components/X
  components/
    Sidebar/                                      used outside nav, or by several nav/components/X
      index.ts                                    export * from "./Sidebar";
      Sidebar.tsx
      Sidebar.unit.spec.tsx
    MainNavbar/
      index.ts
      MainNavbar.tsx                              MainNavbar and its small private components
      types.ts                                    shared by several files under MainNavbar
      BookmarksSection/                           used only by MainNavbar
        index.ts
        BookmarksSection.tsx
        analytics.ts                              used only by BookmarksSection
```

## Nesting

- **Put code at the lowest level that contains all its usages.** This applies to components and to `analytics.ts`, `constants.ts`, `hooks.ts`, `selectors.ts`, `types.ts`, `utils.ts`, and CSS modules. Specs and Storybook stories don't count as usages.
- **Keep the top level for shared code.** A component belongs in `<module>/components/X` only if it's used outside the module, is the module's entry point, or is used by several `<module>/components/X` components. The same test applies to the files at the root of the module.
- **Nest everything else under its consumer.** A component used only by `MainNavbar` lives in `MainNavbar/`. A component used only by `MainNavbar/CollectionTree` lives in `MainNavbar/CollectionTree/`.
- **Import shared code from the same level or above, never from another subtree.** If `BookmarksSection` needs something from `CollectionTree/utils.ts`, move it to `MainNavbar/utils.ts`. A parent imports only the component from a child folder; a type or a helper that both need lives with the parent.
- **Move code when its usages change.** When a second subtree starts using it, move it up. When only one is left, move it down.

## Submodules

A large module can be split into submodules, such as `querying/common`, `querying/parameters`, and `querying/notebook`. Each submodule follows every rule in this file on its own, as if it were a module.

```
querying/
  constants.ts                                    used outside querying, or by several submodules
  common/                                         shared by several submodules
    components/
    types.ts
    utils.ts
  parameters/
    constants.ts  types.ts                        used outside parameters, or by several parameters/components/X
    components/
      DateRangeWidget/                            used outside parameters, or by several parameters/components/X
```

- **Treat the submodule as the module when you apply the nesting rules.** "Outside the module" then means outside the submodule, so a usage in `querying/notebook` is enough to keep a component at the top level of `querying/parameters/components`.
- **Put code that several submodules share, and that none of them owns, in `common`.** `common` follows the same rules inside.
- **Import only from the top level of another submodule**, never from a folder nested inside one of its components.

## Component folders

- **Give a shared component its own folder.** A component used by several files has a folder with its component file, even if it's small.
- **Define small private components inline.** A small component used by one component goes in that component's file, below it, and isn't exported. Give it a folder when it's large, or when it has its own styles, hooks, or spec.
- **`index.ts` contains only `export * from "./X";`**, where `X` is the component file. Don't re-export types, hooks, or utilities from it: import them from `types.ts`, `hooks.ts`, or `utils.ts`. This is about component folders; the public `index.ts` of a module follows `fe-modularization`.
- **Export only the component from the component file.**

## Types

- **Declare `XProps`, `UseXOpts`, `UseXResult`, and other options types right before the function that uses them**, in the same file, and don't export them.
- **Use `types.ts` only for types that several files use**, plus the private types they're built from. Put it at the lowest level that contains all those files.

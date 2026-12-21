---
title: Test components that use the modular embedding SDK
summary: Unit test React components that use the modular embedding SDK without connecting to a Metabase. Replace SDK components with your own, and set the signed-in person.
---

# Test components that use the modular embedding SDK

{% include plans-blockquote.html feature="Modular embedding SDK" sdk=true convert_pro_link_to_embedding=true %}

To unit test your React components without connecting to a Metabase, wrap them in `MetabaseTestProvider`. `MetabaseTestProvider` replaces the SDK's components and hooks with stand-ins that you control. Your tests then check your own code: that your page asks for the right question, passes the right props, and responds when someone clicks.

Import `MetabaseTestProvider` from the SDK's `testing` entry. It's available in version 0.65.3 of the SDK and later.

```ts
import { MetabaseTestProvider } from "@metabase/embedding-sdk-react/testing";
```

## Wrap your component in MetabaseTestProvider

Say you have a page that greets the person who's signed in, and shows them a question:

```tsx
import { StaticQuestion, useCurrentUser } from "@metabase/embedding-sdk-react";

export function SalesPage() {
  const user = useCurrentUser();

  return (
    <main>
      <h1>Sales for {user?.first_name}</h1>
      <StaticQuestion questionId={42} />
    </main>
  );
}
```

This test signs in a made-up person, and replaces the question with a paragraph that shows the question's ID. The test uses [Vitest](https://vitest.dev/), [Testing Library](https://testing-library.com/docs/react-testing-library/intro/), and the matchers from [jest-dom](https://github.com/testing-library/jest-dom):

```tsx
import {
  MetabaseTestProvider,
  createMockUser,
} from "@metabase/embedding-sdk-react/testing";
import { render, screen } from "@testing-library/react";
import { expect, it } from "vitest";

import { SalesPage } from "./SalesPage";

it("shows the sales question to the signed-in person", async () => {
  render(
    <MetabaseTestProvider
      user={createMockUser({ first_name: "Ada" })}
      StaticQuestion={({ questionId }) => <p>Question {questionId}</p>}
    >
      <SalesPage />
    </MetabaseTestProvider>,
  );

  expect(await screen.findByText("Sales for Ada")).toBeInTheDocument();
  expect(await screen.findByText("Question 42")).toBeInTheDocument();
});
```

To run this test, tell Vitest to use [jsdom](https://github.com/jsdom/jsdom) and a setup file. In `vitest.config.ts`:

```ts
import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    environment: "jsdom",
    setupFiles: ["./src/test/setup.ts"],
  },
});
```

The setup file, `src/test/setup.ts`, adds the jest-dom matchers, and removes the rendered components after each test:

```ts
import "@testing-library/jest-dom/vitest";
import { cleanup } from "@testing-library/react";
import { afterEach } from "vitest";

afterEach(cleanup);
```

You must call `cleanup` after each test because you can only render one `MetabaseTestProvider` at a time. If a test fails with `An SDK bundle is already installed`, either the test renders two providers, or the provider from an earlier test is still there because the setup file doesn't call `cleanup`.

`MetabaseTestProvider` takes the place of `MetabaseProvider`, so the component that you test must not render `MetabaseProvider` itself (otherwise the component will fail with `No mock for useInitData`). Keep `MetabaseProvider` in a parent component, like your app's root, and test the components below it.

## MetabaseTestProvider props

All props are optional.

| Prop                                                                     | What it sets                                                                                                                                | Default                                                                                                             |
| ------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------- |
| An SDK component's name, like `StaticQuestion` or `InteractiveDashboard` | The component to render in place of the SDK component. The replacement gets the same props, so it can also call callbacks, like `onCreate`. | Renders nothing, except that `StaticQuestion`, `InteractiveQuestion`, and `DateRangePopover` render their children. |
| `user`                                                                   | The person that `useCurrentUser` returns.                                                                                                   | `null`                                                                                                              |
| `loginStatus`                                                            | The status that `useMetabaseAuthStatus` returns, like `{ status: "loading" }`.                                                              | `{ status: "success" }`                                                                                             |
| `applicationName`                                                        | The name that `useApplicationName` returns.                                                                                                 | `"Metabase"`                                                                                                        |
| `availableFonts`                                                         | The fonts that `useAvailableFonts` returns.                                                                                                 | `[]`                                                                                                                |

## Create mock data

These functions return an object with made-up values. Pass an object to override the values that your test checks, like `createMockDashboard({ name: "Q3 revenue" })`.

- `createMockUser`
- `createMockDashboard`
- `createMockQuestion`
- `createMockCollection`
- `createMockCollectionItem`

## What these tests don't cover

`MetabaseTestProvider` doesn't load questions or dashboards, check permissions, or sign anyone in. To test those, run your app against a real Metabase, for example in end-to-end tests.

`MetabaseTestProvider` also can't mock what these hooks return:

- `useMetabot` returns `null`.
- `useCreateDashboardApi` returns a `createDashboard` function that throws `No mock for createDashboard`.

## Further reading

- [Modular embedding SDK](./introduction.md)
- [Customize loading, error, and empty states](./loading-and-errors.md)

import { useSyncExternalStore } from "react";

import { FixedSizeIcon, Group, Menu, Text, UnstyledButton } from "metabase/ui";

import S from "./DefinitionVariantBar.module.css";
import { FloatingBar } from "./FloatingBar";

/** The metric tree's own iterations, picked in the floating bar. */
const TREE_ITERATIONS = [5, 6, 7] as const;

type TreeIteration = (typeof TREE_ITERATIONS)[number];

const STORAGE_KEY = "metabase.prototypes.metric-tree-iteration-v7";
const listeners = new Set<() => void>();

const readIteration = (): TreeIteration =>
  TREE_ITERATIONS.find(
    (value) => String(value) === window.localStorage.getItem(STORAGE_KEY),
  ) ?? 7;

const subscribe = (listener: () => void) => {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
};

function setTreeIteration(iteration: TreeIteration) {
  window.localStorage.setItem(STORAGE_KEY, String(iteration));
  listeners.forEach((listener) => listener());
}

export function useTreeIteration(): TreeIteration {
  return useSyncExternalStore(subscribe, readIteration);
}

export function TreeIterationBar() {
  const iteration = useTreeIteration();

  return (
    <FloatingBar>
      <Menu position="top" shadow="md">
        <Menu.Target>
          <UnstyledButton className={S.bar} px="md" py={9}>
            <Group gap="xs" wrap="nowrap">
              <Text size="sm" fw={700}>
                Iteration {iteration}
              </Text>
              <FixedSizeIcon name="chevronup" c="text-secondary" />
            </Group>
          </UnstyledButton>
        </Menu.Target>
        <Menu.Dropdown>
          {TREE_ITERATIONS.map((value) => (
            <Menu.Item
              key={value}
              rightSection={
                value === iteration && <FixedSizeIcon name="check" />
              }
              onClick={() => setTreeIteration(value)}
            >
              Iteration {value}
            </Menu.Item>
          ))}
        </Menu.Dropdown>
      </Menu>
    </FloatingBar>
  );
}

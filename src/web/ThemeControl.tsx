import { useState } from 'react';
import * as Select from '@radix-ui/react-select';
import { getNonce } from 'get-nonce';
import { Actions, SelectTrigger, SelectContent, SelectItem } from './ui';

export function ThemeControl() {
  const [theme, setTheme] = useState(
    () => document.documentElement.dataset.theme ?? 'system',
  );
  return (
    <Actions>
      <label id="theme-label" htmlFor="theme">
        Theme
      </label>
      <Select.Root
        value={theme}
        onValueChange={(choice) => {
          setTheme(choice);
          document.documentElement.dataset.theme = choice;
          try {
            localStorage.setItem('phone-relay-theme', choice);
          } catch {
            // Theme selection still works when persistence is blocked.
          }
        }}
      >
        <SelectTrigger id="theme" aria-labelledby="theme-label">
          <Select.Value />
          <Select.Icon aria-hidden="true">⌄</Select.Icon>
        </SelectTrigger>
        <Select.Portal>
          <SelectContent position="popper" sideOffset={4}>
            <Select.Viewport nonce={getNonce()}>
              <SelectItem value="system">
                <Select.ItemText>System</Select.ItemText>
              </SelectItem>
              <SelectItem value="light">
                <Select.ItemText>Light</Select.ItemText>
              </SelectItem>
              <SelectItem value="dark">
                <Select.ItemText>Dark</Select.ItemText>
              </SelectItem>
            </Select.Viewport>
          </SelectContent>
        </Select.Portal>
      </Select.Root>
    </Actions>
  );
}

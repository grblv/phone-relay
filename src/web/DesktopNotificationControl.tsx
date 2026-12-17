import { useState, useSyncExternalStore } from 'react';
import * as Switch from '@radix-ui/react-switch';
import styled from '@emotion/styled';
import {
  desktopNotificationsWanted,
  setDesktopNotifications,
  subscribeDesktopNotifications,
} from './desktopNotificationSetting';
import { Alert } from './ui';

export function DesktopNotificationControl() {
  const on = useSyncExternalStore(
    subscribeDesktopNotifications,
    desktopNotificationsWanted,
  );
  const [error, setError] = useState('');
  if (typeof Notification === 'undefined') return null;
  const change = async (next: boolean) => {
    setError('');
    try {
      await setDesktopNotifications(next);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : String(reason));
    }
  };
  return (
    <Row>
      <label htmlFor="desktop-notifications">Desktop notifications</label>
      <Track
        id="desktop-notifications"
        checked={on}
        onCheckedChange={(next) => void change(next)}
      >
        <Thumb />
      </Track>
      {error && <Alert role="alert">{error}</Alert>}
    </Row>
  );
}

const Row = styled.div({
  display: 'grid',
  gridTemplateColumns: '1fr auto',
  alignItems: 'center',
  gap: 10,
  minHeight: 56,
  padding: '10px 18px',
  borderBottom: '1px solid var(--divider)',
  fontWeight: 500,
  '& [role="alert"]': { gridColumn: '1 / -1', fontWeight: 400 },
});
const Track = styled(Switch.Root)({
  width: 36,
  height: 20,
  padding: 2,
  border: 0,
  borderRadius: 10,
  background: 'var(--unknown)',
  cursor: 'pointer',
  '&[data-state="checked"]': { background: 'var(--primary)' },
});
const Thumb = styled(Switch.Thumb)({
  display: 'block',
  width: 16,
  height: 16,
  borderRadius: 8,
  background: 'var(--surface)',
  '&[data-state="checked"]': { transform: 'translateX(16px)' },
});

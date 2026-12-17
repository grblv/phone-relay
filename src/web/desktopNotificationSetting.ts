const key = 'phone-relay-desktop-notifications';
const changed = 'phone-relay-desktop-notifications-changed';

/** The setting: on unless the owner turned it off or the browser refused. The browser may still have to be asked. */
export function desktopNotificationsWanted(): boolean {
  try {
    return (
      Notification.permission !== 'denied' &&
      localStorage.getItem(key) !== 'off'
    );
  } catch {
    // No Notification API or blocked storage.
    return false;
  }
}

/** Whether this browser shows phone notifications on the desktop now. */
export function desktopNotificationsOn(): boolean {
  return desktopNotificationsWanted() && Notification.permission === 'granted';
}

export function subscribeDesktopNotifications(listener: () => void) {
  window.addEventListener(changed, listener);
  return () => window.removeEventListener(changed, listener);
}

function save(value: 'on' | 'off') {
  localStorage.setItem(key, value);
  window.dispatchEvent(new Event(changed));
}

/** Asks an undecided browser for permission, from a click as Firefox requires; any answer but yes turns the setting off. */
export async function askForDesktopNotifications() {
  if (!desktopNotificationsWanted() || Notification.permission !== 'default')
    return;
  if ((await Notification.requestPermission()) !== 'granted') save('off');
}

/** Turning it on asks for the browser's permission, so it must follow a click; throws why it stays off. */
export async function setDesktopNotifications(on: boolean) {
  if (!on) return save('off');
  const permission = await Notification.requestPermission();
  if (permission === 'denied')
    throw new Error(
      'This browser blocks notifications from Phone Relay. Allow them in its settings for this site.',
    );
  if (permission !== 'granted')
    throw new Error('Allow notifications when the browser asks.');
  save('on');
}

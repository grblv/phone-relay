// Classic, same-origin script runs before first paint without requiring inline CSP exceptions.
document.documentElement.dataset.theme = 'system';
try {
  const theme = localStorage.getItem('phone-relay-theme');
  if (theme === 'light' || theme === 'dark') {
    document.documentElement.dataset.theme = theme;
  }
} catch {
  // Storage can be unavailable in private or restricted browsers.
}

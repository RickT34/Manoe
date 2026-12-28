// Older Core versions omit the ADB driver and capability list.
export function isAdb(row) {
  return /^[a-f0-9]{32}$/.test(row?.id) && (row.driver === undefined || row.driver === "adb");
}

export function supports(row, operation) {
  if (!isAdb(row)) return false;
  const caps = row.capabilities;
  return caps === undefined || (Array.isArray(caps) && caps.includes(operation));
}

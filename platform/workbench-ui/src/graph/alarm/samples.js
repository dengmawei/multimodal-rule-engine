// 两份固定样本相互独立。机组均温事件不能拆算为参与设备的告警。
export const readings = [
  [0, 90], [40, null], [50, 89], [100, 92],
  [120, 83], [130, 79], [150, null], [170, 79]
].map(([at, temperature]) => ({at, temperature}));
export const horizon = 220;

// 时间为从 10:00 起的生效秒数。第二份 E1 的接管延迟不改变归属。
/** @type {Array<[number,string,string,string,string]>} */
const pumpRows = [
  [120, 'D1', 'A0', 'E0R', 'RECOVERED'],
  [300, 'D1', 'A1', 'E1', 'TRIGGERED'],
  [300, 'D1', 'A1', 'E1', 'TRIGGERED'],
  [720, 'D1', 'A1', 'E2', 'RECOVERED'],
  [2700, 'D1', 'A2', 'E3', 'TRIGGERED'],
  [3598, 'D2', 'A3', 'E4', 'TRIGGERED'],
  [3600, 'D1', 'A2', 'E5', 'RECOVERED'],
  [4080, 'D1', 'A4', 'E6', 'TRIGGERED'],
  [4500, 'D2', 'A3', 'E7', 'RECOVERED'],
  [6000, 'D1', 'A4', 'E8', 'RECOVERED']
];
export const pumpEvents = pumpRows.map(([at, device, episodeId, eventId, transition]) =>
  ({at, device, episodeId, eventId, transition, group:'U01', source:'pump'}));

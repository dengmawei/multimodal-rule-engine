// 多层资产设计样本。每次从同一组采样和原始归属推演，不读取或修改用户目录。
const base = [
  {id:'P101',group:'GA',rated:75,actual:60},
  {id:'P102',group:'GA',rated:100,actual:50},
  {id:'P103',group:'GB',rated:30,actual:24}
];

export function loadSample(scenario) {
  const pumps = base.map(pump => {
    const rated = scenario === 'rating' && pump.id === 'P101' ? 80 : pump.rated;
    const group = scenario === 'transfer' && pump.id === 'P102' ? 'GB' : pump.group;
    return {...pump,rated,group,percent:100*pump.actual/rated};
  });
  const sum = (rows,key) => rows.reduce((total,row) => total+row[key],0);
  const mean = rows => sum(rows,'percent')/rows.length;
  const groups = ['GA','GB'].map(id => {
    const members = pumps.filter(pump => pump.group === id);
    return {id,members:members.map(p => p.id),percent:mean(members)};
  });

  // 装置按泵身份等权。生产机组、冷却回路和集合均不可增加泵的权重。
  return {pumps,groups,pumpMean:mean(pumps),groupMean:mean(groups),
    totalRatio:100*sum(pumps,'actual')/sum(pumps,'rated')};
}

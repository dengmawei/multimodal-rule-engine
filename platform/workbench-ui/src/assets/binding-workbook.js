import {unzipSync} from 'fflate';
import {check} from '../acquisition/stream.js';
import {columns} from './binding-list.js';

// 工作簿仅用于本机预检。限制解包体积，拒绝多表、公式、隐藏行、错列和 Excel 自动转型。
export async function readBindings(file) {
  check(file.name.toLowerCase().endsWith('.xlsx') && file.size <= 1024*1024);
  const names = new Set();
  let size = 0;
  const files = unzipSync(new Uint8Array(await file.arrayBuffer()), {filter(entry) {
    size += entry.originalSize;
    check(size <= 4*1024*1024 && names.size < 100 && !names.has(entry.name));
    names.add(entry.name);
    return ['xl/workbook.xml','xl/_rels/workbook.xml.rels','xl/sharedStrings.xml',
      'xl/worksheets/sheet1.xml'].includes(entry.name);
  }});
  function xml(path) {
    const text = new TextDecoder('utf-8',{fatal:true}).decode(files['xl/'+path]);
    check(!text.includes('<!DOCTYPE'));
    const doc = new DOMParser().parseFromString(text,'application/xml');
    check(!doc.querySelector('parsererror'));
    return doc;
  }

  const sheets = xml('workbook.xml').querySelectorAll('sheet');
  check(sheets.length === 1);
  const sheet = sheets[0];
  if (sheet.getAttribute('name') === 'catalog') throw new Error('EXTERNAL_CATALOG');
  check(sheet.getAttribute('name') === 'bindings' && (sheet.getAttribute('state') ?? 'visible') === 'visible');
  const relations = xml('_rels/workbook.xml.rels').querySelectorAll('Relationship');
  const link = Array.from(relations).find(r => r.getAttribute('Id') === sheet.getAttribute('r:id'));
  check(['worksheets/sheet1.xml','/xl/worksheets/sheet1.xml'].includes(link?.getAttribute('Target')));

  const strings = files['xl/sharedStrings.xml'] ?
    Array.from(xml('sharedStrings.xml').querySelectorAll('si'), item => item.textContent) : [];
  const doc = xml('worksheets/sheet1.xml');
  const rows = doc.querySelectorAll('sheetData > row');
  check(!doc.querySelector('f,mergeCell') && rows.length >= 2 && rows.length <= 501);
  const values = Array.from(rows,(row,i) => {
    check(!['1','true'].includes(row.getAttribute('hidden')) && row.children.length === columns.length);
    return Array.from(row.children,(cell,j) => {
      check(cell.getAttribute('r') === String.fromCharCode(65+j)+(i+1));
      const type = cell.getAttribute('t');
      check(type === 's' || type === 'inlineStr');
      const value = type === 's' ? strings[Number(cell.querySelector('v')?.textContent)] :
        cell.querySelector('is')?.textContent;
      check(value && value.length <= 128);
      return value;
    });
  });
  check(columns.every((name,j) => values[0][j] === name));
  return values.slice(1).map(row => Object.fromEntries(columns.map((name,j) => [name,row[j]])));
}

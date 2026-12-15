import {copyWireValue} from '../preview/wire-values.js';

function decimalIdentity(text){
  const match=/^(-?)(\d+)(?:\.(\d+))?(?:[eE]([+-]?\d+))?$/.exec(text);
  if(!match)return null;
  const [,sign,integer,fraction='',power='0']=match;
  const coefficient=(integer+fraction).replace(/^0+/,'');
  if(!coefficient)return '0';
  const digits=coefficient.replace(/0+$/,'');
  return `${sign}${digits}e${BigInt(power)-BigInt(fraction.length)+BigInt(coefficient.length-digits.length)}`;
}

/** 配置源始终是 JSON 文本。只有可无损往返的数值才进入采用 JS 公共值的页面桥。 */
export function configForPage(raw){
  if(typeof raw!=='string'||raw.length>65536)throw new Error('WIRE_LIMIT');
  const value=JSON.parse(raw);
  if(!value||typeof value!=='object'||Array.isArray(value))throw new Error('CONFIG_OBJECT_REQUIRED');
  const tokens=raw.match(/"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|[{}\[\]:,]|true|false|null/gs)??[];
  const objects=[];
  for(let index=0;index<tokens.length;index++){
    const token=tokens[index];
    if(token==='{'||token==='['){objects.push(token==='{'?new Set():null);continue;}
    if(token==='}'||token===']'){objects.pop();continue;}
    if(token.startsWith('"')){
      if(tokens[index+1]===':'){
        const key=JSON.parse(token),fields=objects.at(-1);
        if(fields.has(key))throw new Error('CONFIG_DUPLICATE_FIELD');
        fields.add(key);
      }
      continue;
    }
    if(!/^-?\d/.test(token))continue;
    const number=Number(token);
    if(!Number.isFinite(number)||(Number.isInteger(number)&&!Number.isSafeInteger(number))
        ||decimalIdentity(token)!==decimalIdentity(JSON.stringify(number)))throw new Error('CONFIG_EXACT_JSON_REQUIRED');
  }
  return copyWireValue(value);
}

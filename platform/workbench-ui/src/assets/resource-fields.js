import {identity,exactFields} from '../preview/wire-values.js';

export function requireField(valid,pointer,code='INVALID_FIELD'){
  if(!valid) throw Object.assign(new Error(code),{code,pointer});
}

export function fields(row,keys,path){
  try{ exactFields(row,keys.split(' ')); }
  catch{ requireField(false,path); }
}

export function token(value,path){
  try{ identity(value); }
  catch{ requireField(false,path,'INVALID_ID'); }
}

export function label(value,path){
  requireField(typeof value==='string'&&value.trim()&&value.length<=1024&&!/[\x00-\x1f\x7f-\x9f]/.test(value),path);
}

export function millis(value,path){
  requireField(typeof value==='string'&&/^(0|-?[1-9]\d*)$/.test(value)&&
    Math.abs(Number(value))<=8640000000000000,path,'INVALID_TIME');
  return Number(value);
}

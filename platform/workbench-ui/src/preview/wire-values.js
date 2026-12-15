// Transport-shape validation only. Schema/type validation remains authoritative on the server.
// int64 and decimal wire strings stay strings; no numeric inference, defaults or rounding.
export function copyWireValue(input) {
  let nodes=0,characters=0;
  const ancestors=new Set();
  function copy(value,depth) {
    if(++nodes>10000 || depth>64) throw new Error('WIRE_LIMIT');
    if(value===null || typeof value==='boolean') return value;
    if(typeof value==='string') {
      characters+=value.length; if(characters>65536) throw new Error('WIRE_LIMIT'); return value;
    }
    if(typeof value==='number') {
      if(!Number.isFinite(value) || Object.is(value,-0)) throw new Error('WIRE_NUMBER_INVALID'); return value;
    }
    if(typeof value!=='object' || ancestors.has(value)) throw new Error('WIRE_VALUE_INVALID');
    const array=Array.isArray(value);
    if(!array && ![Object.prototype,null].includes(Object.getPrototypeOf(value))) throw new Error('WIRE_PRIVATE_OBJECT');
    const descriptors=Object.getOwnPropertyDescriptors(value);
    if(Reflect.ownKeys(descriptors).some(key=>typeof key!=='string')) throw new Error('WIRE_VALUE_INVALID');
    ancestors.add(value); const result=array ? [] : {};
    if(array && (value.length>10000 || Object.keys(descriptors).length!==value.length+1)) throw new Error('WIRE_ARRAY_INVALID');
    const keys=array ? Array.from({length:value.length},(_,i)=>String(i)) : Object.keys(descriptors).sort();
    for(const key of keys) {
      const descriptor=descriptors[key];
      if(!descriptor || !Object.hasOwn(descriptor,'value') || !descriptor.enumerable) throw new Error('WIRE_VALUE_INVALID');
      characters+=key.length; if(characters>65536) throw new Error('WIRE_LIMIT');
      Object.defineProperty(result,key,{value:copy(descriptor.value,depth+1),enumerable:true,writable:true,configurable:true});
    }
    ancestors.delete(value); return result;
  }
  const result=copy(input,0);
  if(new TextEncoder().encode(JSON.stringify(result)).byteLength>65536) throw new Error('WIRE_LIMIT');
  return result;
}
export const canonicalWireValue=value=>JSON.stringify(copyWireValue(value));
export function exactFields(value,required,optional=[]) {
  if(value===null || Array.isArray(value) || typeof value!=='object'
      || required.some(key=>!Object.hasOwn(value,key))
      || Object.keys(value).some(key=>!required.includes(key)&&!optional.includes(key))) throw new Error('BRIDGE_SHAPE_INVALID');
}
export function revision(value) {
  if(typeof value!=='string' || !/^(0|[1-9][0-9]{0,127})$/.test(value)) throw new Error('BRIDGE_REVISION_INVALID');
  return BigInt(value);
}
export function identity(value) {
  if(typeof value!=='string' || !/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/.test(value)) throw new Error('BRIDGE_IDENTITY_INVALID');
  return value;
}

/** 同一视图只采用最新读取意图；网络完成顺序不决定用户当前选择。 */
export class LatestRead {
  #sequence=0;
  invalidate(){this.#sequence++;}
  async run(work,accept,reject){
    const sequence=++this.#sequence;
    try{const value=await work();if(sequence===this.#sequence)accept(value);}
    catch(error){if(sequence===this.#sequence)reject(error);}
  }
}

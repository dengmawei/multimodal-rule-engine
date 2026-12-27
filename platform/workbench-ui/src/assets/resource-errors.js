const messages={
  INVALID_VERSION:'版本须填写规范的非负整数',INVALID_ID:'请用字母或数字开头，后续可含点、短横线、下划线和冒号',
  INVALID_TIME:'请检查日期、时刻和时区偏移',INVALID_ZONE:'请选择有效时区',
  EMPTY_CALENDAR:'至少保留一个生产日',EMPTY_PRODUCTION_DAY:'生产日缺班，无班时请明确标为未排班',
  INVALID_SHIFT:'结束必须晚于开始',CALENDAR_GAP:'缺班，请补齐空档或明确标为未排班',
  CALENDAR_OVERLAP:'班次重叠，请核对交班时间',INCOMPLETE_REPLACEMENT:'整日替换未覆盖日切边界',
  CUTOVER_MISMATCH:'首末班须与生产日切对齐',DUPLICATE_SHIFT:'同日班次编码重复',
  PRODUCTION_DATE_DISCONTINUITY:'生产日期不连续',INVALID_MAINTENANCE:'检修结束必须晚于开始',
  MAINTENANCE_OUT_OF_RANGE:'检修超出日历范围',INVALID_RANGE:'有效期结束必须晚于开始',
  EMPTY_SCOPE:'请添加计量点',EMPTY_COVERAGE:'请填写覆盖对象',INVALID_MULTIPLIER:'请填写正数倍率',
  DUPLICATE_METER:'计量点重复',UNKNOWN_METER:'包含的分表不存在',INCONSISTENT_COVERAGE:'总表未覆盖分表的全部对象',
  METER_INCLUSION_CYCLE:'计量包含关系成环',INCLUDED_METER:'总表与所含分表不能相加',
  DIRECTION_MISMATCH:'计量方向不同',UNIT_MISMATCH:'计量单位不同',UNPROVEN_ADDITIVITY:'覆盖重叠或未穷尽，不能加总',
  COVERAGE_MISMATCH:'覆盖与目标不一致',EMPTY_SELECTION:'请选择计量点',
  CALENDAR_SOURCE_AMBIGUOUS:'同层有多个日历来源，请核对上级默认日历',
  CALENDAR_SOURCE_MISSING:'未找到继承日历，请检查本级和上级默认值',
  CALENDAR_VERSION_MISSING:'原日历版本不存在，请重新选择日历（/calendar/publishedVersion）',
  METERING_VERSION_MISSING:'原计量版本不存在，请重新选择范围',
  RESOURCE_VERSION_MISMATCH:'返回版本与选择不符，已停止展示',
  RESOURCE_VERSION_CONFLICT:'该版本已有不同内容，请核对版本',
  ASSET_REVISION_CONFLICT:'目录修订已变化，请重新读取'
};

export function message(error,fallback='请核对必填项和格式'){
  return Object.hasOwn(messages,error?.code)?messages[error.code]:fallback;
}

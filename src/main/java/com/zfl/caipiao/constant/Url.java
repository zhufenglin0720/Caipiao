package com.zfl.caipiao.constant;

/**
 * @author zfl
 */
public class Url {

    /** 体彩排列三最近开奖。期号 lotteryDrawNum，号码 lotteryDrawResult，如 5 0 4。 */
    public static final String PL3_URL = "https://webapi.sporttery.cn/gateway/lottery/getHistoryPageListV1.qry?gameNo=35&provinceId=0&pageSize=30&isVerify=1&pageNo=1";

    /** 福彩3D最近开奖。期号 code，号码 red，如 2,2,6。 */
    public static final String SD_URL = "https://www.cwl.gov.cn/cwl_admin/front/cwlkj/search/kjxx/findDrawNotice?name=3d&pageNo=1&pageSize=30&systemType=PC";

}

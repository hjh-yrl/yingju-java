package com.yingju.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yingju.entity.PointsTransaction;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;

public interface PointsTransactionMapper extends BaseMapper<PointsTransaction> {

    /**
     * [v134] 按类型聚合某用户的历史累计金额。
     * <p>背景：{@code GET /points} 明细只取最近 200 条，前端若对返回的列表求和，
     * 早期记录被挤出窗口后「累计充值」会显示成 0（实测充值 20 万仍显示 0）。
     * 累计口径必须由服务端 SQL 聚合。
     */
    @Select("SELECT COALESCE(SUM(credits), 0) FROM points_transactions WHERE user_id = #{userId} AND type = #{type}")
    BigDecimal sumCreditsByType(@Param("userId") String userId, @Param("type") String type);
}

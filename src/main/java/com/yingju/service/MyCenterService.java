package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.ApiCallLog;
import com.yingju.entity.Tenant;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.TenantMapper;
import com.yingju.util.Secure;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 用户中心只读聚合（B1 批）：GET /call-logs（本人最近 100 条调用日志）、GET /my-tenant。
 */
@Service
public class MyCenterService {

    private final ApiCallLogMapper apiCallLogMapper;
    private final TenantMapper tenantMapper;

    public MyCenterService(ApiCallLogMapper apiCallLogMapper, TenantMapper tenantMapper) {
        this.apiCallLogMapper = apiCallLogMapper;
        this.tenantMapper = tenantMapper;
    }

    public Dtos.CallLogsResp callLogs(String userId) {
        List<ApiCallLog> rows = apiCallLogMapper.selectList(new LambdaQueryWrapper<ApiCallLog>()
                .eq(ApiCallLog::getUserId, userId)
                .orderByDesc(ApiCallLog::getCreatedAt)
                .last("limit 100"));
        List<Dtos.CallLogDto> list = new ArrayList<>();
        for (ApiCallLog l : rows) {
            JsonNode attempted = Mappers.parseNode(l.getAttemptedChannels());
            list.add(new Dtos.CallLogDto(l.getId(), Secure.fmtCn(l.getCreatedAt()), l.getNodeId(),
                    l.getNodeName(), l.getProviderName(), l.getModelName(), l.getStatus(),
                    l.getDuration(), l.getTokens(), nz(l.getCredits()), l.getRetryCount(), l.getError(),
                    l.getChannelId(), l.getFailover() != null && l.getFailover() == 1,
                    attempted == null ? new ArrayList<>() : attempted));
        }
        return new Dtos.CallLogsResp(list);
    }

    public Dtos.MyTenantResp myTenant(String tenantId) {
        if (tenantId == null) {
            return new Dtos.MyTenantResp(null);
        }
        Tenant t = tenantMapper.selectById(tenantId);
        if (t == null) {
            return new Dtos.MyTenantResp(null);
        }
        JsonNode perms = Mappers.parseNode(t.getPermissions());
        return new Dtos.MyTenantResp(new Dtos.TenantDto(t.getId(), t.getName(), t.getStatus(), t.getQuota(),
                t.getUsedQuota(), t.getUserCount(), t.getProjectCount(), Secure.fmtCn(t.getCreatedAt()),
                perms == null ? new ArrayList<>() : perms, "", ""));
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}

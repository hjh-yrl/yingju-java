package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.MemberLevel;
import com.yingju.entity.Package;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.RechargeOrder;
import com.yingju.entity.User;
import com.yingju.mapper.MemberLevelMapper;
import com.yingju.mapper.PackageMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.RechargeOrderMapper;
import com.yingju.mapper.TenantMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.util.Secure;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 套餐/会员（B1 批，语义对齐线上 /packages、/member-levels）：
 *  - GET /packages 只读列表（未登录可看）；POST /packages/order 下单直充（需登录）；
 *    实付 = 套餐价 × 套餐折扣 × 会员等级折扣（四舍五入 2 位）；写订单 + 加积分 + 流水 + 销量 +1
 *  - GET /member-levels 会员等级只读列表
 */
@Service
public class PackagesService {

    private final PackageMapper packageMapper;
    private final MemberLevelMapper memberLevelMapper;
    private final RechargeOrderMapper orderMapper;
    private final UserMapper userMapper;
    private final TenantMapper tenantMapper;
    private final PointsTransactionMapper txMapper;

    public PackagesService(PackageMapper packageMapper, MemberLevelMapper memberLevelMapper,
                           RechargeOrderMapper orderMapper, UserMapper userMapper, TenantMapper tenantMapper,
                           PointsTransactionMapper txMapper) {
        this.packageMapper = packageMapper;
        this.memberLevelMapper = memberLevelMapper;
        this.orderMapper = orderMapper;
        this.userMapper = userMapper;
        this.tenantMapper = tenantMapper;
        this.txMapper = txMapper;
    }

    public Dtos.PackagesResp listPackages() {
        List<Package> rows = packageMapper.selectList(new LambdaQueryWrapper<Package>()
                .orderByAsc(Package::getPrice));
        List<Dtos.PkgDto> list = new ArrayList<>();
        for (Package p : rows) {
            list.add(new Dtos.PkgDto(p.getId(), p.getName(), p.getPrice(), p.getCredits(), p.getBonusCredits(),
                    p.getIsLimited(), p.getDiscount(), p.getStatus(), p.getSalesCount(),
                    Secure.fmtCn(p.getCreatedAt())));
        }
        return new Dtos.PackagesResp(list);
    }

    /* [v293] 原 `Dtos.OrderResp order(LoginUser, String)` 已删除。
       它做的事是「白送」：写一条 status='paid' 的充值订单 + 直接给 users.credits 加数 + 写流水，
       全程不收一分钱。任何人登录后点一下套餐按钮就能无限拿积分，而积分背后是火山的真实调用成本。
       现在买套餐统一走 PayService.create(传 packageId)，到账必须经过支付回调/主动查单 +
       PaySettleService.settle 的条件更新，全项目只有那一个地方能给订单置为 paid。 */

    public Dtos.MemberLevelsResp memberLevels() {
        List<MemberLevel> rows = memberLevelMapper.selectList(new LambdaQueryWrapper<MemberLevel>()
                .orderByAsc(MemberLevel::getLevel));
        List<Dtos.MemberLevelDto> list = new ArrayList<>();
        for (MemberLevel l : rows) {
            list.add(new Dtos.MemberLevelDto(l.getId(), l.getLevel(), l.getName(), l.getDiscount(),
                    l.getBenefits(), l.getStatus()));
        }
        return new Dtos.MemberLevelsResp(list);
    }
}

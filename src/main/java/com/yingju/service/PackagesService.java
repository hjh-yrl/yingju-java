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

    public Dtos.OrderResp order(LoginUser user, String packageId) {
        Package pkg = packageId == null ? null : packageMapper.selectById(packageId);
        if (pkg == null) {
            throw ApiException.notFound("套餐不存在");
        }
        if (pkg.getStatus() == null || !"enabled".equals(pkg.getStatus())) {
            throw ApiException.badRequest("套餐已下架，请选择其他套餐");
        }
        /* 实付 = 套餐价 × 活动折扣 × 会员折扣 */
        BigDecimal pkgDiscount = pkg.getDiscount() == null ? BigDecimal.ONE : pkg.getDiscount();
        BigDecimal levelDiscount = BigDecimal.ONE;
        MemberLevel lvl = user.memberLevel() == null ? null : memberLevelMapper.selectOne(
                new LambdaQueryWrapper<MemberLevel>().eq(MemberLevel::getLevel, user.memberLevel()).last("limit 1"));
        if (lvl != null && lvl.getDiscount() != null) {
            levelDiscount = lvl.getDiscount();
        }
        BigDecimal price = pkg.getPrice() == null ? BigDecimal.ZERO : pkg.getPrice();
        BigDecimal actual = price.multiply(pkgDiscount).multiply(levelDiscount).setScale(2, RoundingMode.HALF_UP);

        int credits = (pkg.getCredits() == null ? 0 : pkg.getCredits())
                + (pkg.getBonusCredits() == null ? 0 : pkg.getBonusCredits());
        /* [v187][bugfix-同族加固] 🔴 加积分必须**原子自增 + 回读**：
           原写法「读旧值 → 加 → 整值写回」并发下会**静默丢积分**（同一用户同时买两个套餐 /
           点了两次 → 后写覆盖前写 → 少加一份，且不报错）。与扣费同一根因：运算下沉到 SQL。 */
        userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits + " + credits)
                .eq(User::getId, user.id()));
        User after = userMapper.selectById(user.id());
        int newBalance = after == null || after.getCredits() == null ? credits : after.getCredits();

        Date now = new Date();
        RechargeOrder order = new RechargeOrder();
        order.setId(Secure.uuid());
        order.setUserId(user.id());
        order.setPackageId(pkg.getId());
        order.setOriginalPrice(price);
        order.setActualPrice(actual);
        order.setCredits(pkg.getCredits() == null ? 0 : pkg.getCredits());
        order.setBonusCredits(pkg.getBonusCredits() == null ? 0 : pkg.getBonusCredits());
        order.setStatus("paid");
        order.setCreatedAt(now);
        orderMapper.insert(order);

        PointsTransaction tx = new PointsTransaction();
        tx.setId(Secure.uuid());
        tx.setUserId(user.id());
        tx.setType("recharge");
        tx.setCredits(BigDecimal.valueOf(credits));
        tx.setProjectId("-");
        tx.setNodeName("充值·" + pkg.getName());
        tx.setModelName("-");
        tx.setTokens(0);
        tx.setBalanceAfter(BigDecimal.valueOf(newBalance));
        tx.setStatus("success");
        tx.setCreatedAt(now);
        txMapper.insert(tx);

        int sales = pkg.getSalesCount() == null ? 0 : pkg.getSalesCount();
        packageMapper.update(null, new LambdaUpdateWrapper<Package>()
                .set(Package::getSalesCount, sales + 1)
                .eq(Package::getId, pkg.getId()));
        return new Dtos.OrderResp(newBalance, credits, actual);
    }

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

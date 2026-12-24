/**
 * Copyright (C) 2026
 * All rights reserved, Designed By www.joolun.com
 * 注意：
 * 本软件为www.joolun.com开发研制，项目使用请保留此说明
 */
package com.joolun.mall.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.joolun.mall.entity.FreightTemplat;
import com.joolun.mall.entity.GoodsSku;
import com.joolun.mall.entity.GoodsSpu;
import com.joolun.mall.entity.ShoppingCart;
import com.joolun.mall.mapper.ShoppingCartMapper;
import com.joolun.mall.service.FreightTemplatService;
import com.joolun.mall.service.GoodsSpuService;
import com.joolun.mall.service.ShoppingCartService;
import com.joolun.mall.support.MallGoodsSkuSupport;
import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 购物车服务。
 * 按 SKU 维度维护购物车行，业务 userId 统一表示 mall_user.id。
 *
 * @author www.joolun.com
 */
@Service
@AllArgsConstructor
public class ShoppingCartServiceImpl extends ServiceImpl<ShoppingCartMapper, ShoppingCart> implements ShoppingCartService {

	private final GoodsSpuService goodsSpuService;
	private final MallGoodsSkuSupport mallGoodsSkuSupport;
	private final FreightTemplatService freightTemplatService;

	@Override
	@Transactional(rollbackFor = Exception.class)
	public boolean save(ShoppingCart entity) {
		// 保存逻辑等价于按 userId + skuId 做 upsert。
		// 同一用户重复加入同一 SKU 时，只叠加数量，不新增重复行。
		fillSkuSnapshot(entity);
		ShoppingCart shoppingCart = baseMapper.selectOne(Wrappers.<ShoppingCart>lambdaQuery()
				.eq(ShoppingCart::getUserId, entity.getUserId())
				.eq(ShoppingCart::getSkuId, entity.getSkuId()));
		if (shoppingCart != null) {
			entity.setId(shoppingCart.getId());
			entity.setQuantity(entity.getQuantity() + shoppingCart.getQuantity());
			return super.updateById(entity);
		}
		return super.save(entity);
	}

	@Override
	@Transactional(rollbackFor = Exception.class)
	public boolean updateById(ShoppingCart entity) {
		// 商品页切换规格时 skuId 可能变化。
		// 如果目标 skuId 已存在购物车记录，则把数量合并到同一行。
		fillSkuSnapshot(entity);
		ShoppingCart shoppingCart = baseMapper.selectOne(Wrappers.<ShoppingCart>lambdaQuery()
				.eq(ShoppingCart::getUserId, entity.getUserId())
				.eq(ShoppingCart::getSkuId, entity.getSkuId()));
		if (shoppingCart != null && !entity.getId().equals(shoppingCart.getId())) {
			entity.setQuantity(entity.getQuantity() + shoppingCart.getQuantity());
			baseMapper.deleteById(shoppingCart.getId());
		}
		return super.updateById(entity);
	}

	@Override
	public IPage<ShoppingCart> page2(IPage<ShoppingCart> page, ShoppingCart shoppingCart) {
		// 保持原有页面返回结构，但把 goodsSpu 上的临时价格、库存补成当前 SKU 的值，
		// 这样旧页面代码仍可直接读取 goodsSpu.salesPrice / stock。
		IPage<ShoppingCart> result = baseMapper.selectPage2(page, shoppingCart);
		Map<String, FreightTemplat> freightTemplatMap = loadFreightTemplatMap(result.getRecords());
		result.getRecords().forEach(record -> fillPageSkuData(record, freightTemplatMap));
		return result;
	}

	/**
	 * 一次性加载当前页商品绑定的运费模板，避免逐行查库。
	 *
	 * @param records 购物车记录
	 * @return 模板ID -> 模板
	 */
	private Map<String, FreightTemplat> loadFreightTemplatMap(List<ShoppingCart> records) {
		if (records == null || records.isEmpty()) {
			return Collections.emptyMap();
		}
		Set<String> templateIds = records.stream()
				.map(ShoppingCart::getGoodsSpu)
				.filter(spu -> spu != null && StrUtil.isNotBlank(spu.getFreightTemplateId()))
				.map(GoodsSpu::getFreightTemplateId)
				.collect(Collectors.toSet());
		if (templateIds.isEmpty()) {
			return Collections.emptyMap();
		}
		return freightTemplatService.listByIds(templateIds).stream()
				.collect(Collectors.toMap(FreightTemplat::getId, Function.identity(), (left, right) -> left));
	}

	/**
	 * 把购物车行整理成稳定的 SKU 快照。
	 * skuId、价格、图片、规格文案、spuId 都在这里统一补齐。
	 *
	 * @param entity 购物车实体
	 */
	private void fillSkuSnapshot(ShoppingCart entity) {
		if (StrUtil.isBlank(entity.getSkuId()) && StrUtil.isNotBlank(entity.getId())) {
			ShoppingCart current = getById(entity.getId());
			if (current != null) {
				if (StrUtil.isBlank(entity.getSpuId())) {
					entity.setSpuId(current.getSpuId());
				}
				entity.setSkuId(current.getSkuId());
			}
		}
		GoodsSku goodsSku = mallGoodsSkuSupport.resolveSku(entity.getSpuId(), entity.getSkuId(), true);
		if (goodsSku == null) {
			throw new IllegalArgumentException("规格商品不存在");
		}
		GoodsSpu goodsSpu = goodsSpuService.getById(goodsSku.getSpuId());
		if (goodsSpu == null) {
			throw new IllegalArgumentException("商品不存在");
		}
		entity.setSpuId(goodsSku.getSpuId());
		entity.setSkuId(goodsSku.getId());
		entity.setAddPrice(goodsSku.getSalesPrice());
		entity.setSpuName(goodsSpu.getName());
		entity.setPicUrl(StrUtil.blankToDefault(goodsSku.getPicUrl(), firstPic(goodsSpu.getPicUrls())));
		entity.setSpecInfo(mallGoodsSkuSupport.buildSpecInfo(goodsSku.getId()));
	}

	/**
	 * 兼容旧页面结构，把当前 SKU 的展示数据补到关联商品对象中。
	 * 同时把 SKU 和运费模板带到购物车行上，供结算页计算运费。
	 *
	 * @param shoppingCart 购物车记录
	 * @param freightTemplatMap 模板ID -> 运费模板
	 */
	private void fillPageSkuData(ShoppingCart shoppingCart, Map<String, FreightTemplat> freightTemplatMap) {
		if (shoppingCart.getGoodsSpu() == null) {
			return;
		}
		// 分页里的 goodsSpu 来自 association 嵌套子查询，MyBatis 的会话级缓存会让同一 SPU 的
		// 多条购物车记录拿到同一个对象引用。如果直接在这个对象上回填 SKU 的价格、库存，
		// 后一行的数据会覆盖前面所有行，导致不同规格的购物车价格显示成同一个。
		// 因此先复制出当前行独立的商品对象，再回填当前 SKU 的展示字段。
		GoodsSpu goodsSpu = BeanUtil.copyProperties(shoppingCart.getGoodsSpu(), GoodsSpu.class);
		shoppingCart.setGoodsSpu(goodsSpu);
		GoodsSku goodsSku = mallGoodsSkuSupport.resolveSku(shoppingCart.getSpuId(), shoppingCart.getSkuId(), false);
		if (goodsSku == null) {
			return;
		}
		shoppingCart.setGoodsSku(goodsSku);
		shoppingCart.setAddPrice(goodsSku.getSalesPrice());
		shoppingCart.setPicUrl(StrUtil.blankToDefault(goodsSku.getPicUrl(), shoppingCart.getPicUrl()));
		shoppingCart.setSpecInfo(mallGoodsSkuSupport.buildSpecInfo(goodsSku.getId()));
		goodsSpu.setSalesPrice(goodsSku.getSalesPrice());
		goodsSpu.setMarketPrice(goodsSku.getMarketPrice());
		goodsSpu.setCostPrice(goodsSku.getCostPrice());
		goodsSpu.setStock(goodsSku.getStock());
		String templateId = goodsSpu.getFreightTemplateId();
		if (StrUtil.isNotBlank(templateId)) {
			goodsSpu.setFreightTemplat(freightTemplatMap.get(templateId));
		}
	}

	private String firstPic(String[] picUrls) {
		if (picUrls == null || picUrls.length == 0) {
			return null;
		}
		return picUrls[0];
	}
}

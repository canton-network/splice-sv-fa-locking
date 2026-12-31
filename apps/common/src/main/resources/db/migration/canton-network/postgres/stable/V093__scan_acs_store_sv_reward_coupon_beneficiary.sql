-- The beneficiary of an SvRewardCoupon, for Scan's lookup of a party's coupons.
alter table scan_acs_store add column sv_reward_coupon_beneficiary text;

<template>
  <main :class="[prefixCls, { 'is-dark': appStore.getIsDark }]">
    <div class="ambient ambient--cyan" aria-hidden="true"></div>
    <div class="ambient ambient--pink" aria-hidden="true"></div>

    <!-- 左上角的 logo + 系统标题，右上角的主题、语言选择 -->
    <header class="login-header">
      <div class="brand">
        <span class="brand-mark">
          <img alt="" src="@/assets/imgs/logo-buildcloud.svg" />
        </span>
        <span class="brand-name">{{ underlineToHump(appStore.getTitle) }}</span>
      </div>
      <div class="login-tools">
        <ThemeSwitch
          :model-value="appStore.getIsDark"
          @update:model-value="appStore.setIsDark($event)"
        />
        <span class="tool-divider" aria-hidden="true"></span>
        <LocaleDropdown color="var(--login-tool-color)" />
      </div>
    </header>

    <!-- 左边的欢迎语 + 施工总平面场景（装饰节点不进入读屏） -->
    <section class="login-visual">
      <div class="visual-copy">
        <div class="visual-kicker" aria-hidden="true">
          <span></span>{{ t('login.kicker') }}
        </div>
        <h1>{{ t('login.welcome') }}</h1>
        <p>{{ t('login.message') }}</p>
      </div>

      <!--
        建筑行业专属的视觉：一张概念性的「施工总平面图」。
        用三条标高线承载项目进度、材料、报表三类真实业务，而非通用仪表盘插图。
      -->
      <div class="plan-scene" aria-hidden="true">
        <div class="plan-grid"></div>

        <!-- 标高基准线 -->
        <div class="plan-axis">
          <span class="axis-mark axis-mark--top"></span>
          <span class="axis-mark axis-mark--mid"></span>
          <span class="axis-mark axis-mark--base"></span>
        </div>

        <!-- 楼主线段：三段进度，最后一段为进行中 -->
        <div class="plan-floor plan-floor--one">
          <span class="floor-label">{{ t('login.scene.project') }}</span>
          <i class="floor-bar floor-bar--done" style="width: 62%"></i>
          <i class="floor-bar floor-bar--live" style="width: 24%"></i>
        </div>

        <div class="plan-floor plan-floor--two">
          <span class="floor-label">{{ t('login.scene.material') }}</span>
          <i class="floor-bar floor-bar--done" style="width: 81%"></i>
        </div>

        <div class="plan-floor plan-floor--three">
          <span class="floor-label">{{ t('login.scene.report') }}</span>
          <i class="floor-bar floor-bar--done" style="width: 46%"></i>
          <i class="floor-bar floor-bar--live" style="width: 18%"></i>
        </div>

        <!-- 塔吊：整个场景唯一的「有生命」元素，表示工地正在作业 -->
        <div class="plan-crane">
          <span class="crane-mast"></span>
          <span class="crane-arm"></span>
          <span class="crane-cable"></span>
          <span class="crane-hook"></span>
        </div>
      </div>
    </section>

    <!-- 右边的登录界面 -->
    <section class="form-stage">
      <div class="form-card">
        <!-- 账号登录 -->
        <LoginForm class="w-full" />
        <!-- 手机登录 -->
        <MobileForm class="w-full" />
        <!-- 二维码登录 -->
        <QrCodeForm class="w-full" />
        <!-- 注册 -->
        <RegisterForm class="w-full" />
        <!-- 三方登录 -->
        <SSOLoginVue class="w-full" />
        <!-- 忘记密码 -->
        <ForgetPasswordForm class="w-full" />
      </div>
    </section>
  </main>
</template>
<script lang="ts" setup>
import { underlineToHump } from '@/utils'

import { useDesign } from '@/hooks/web/useDesign'
import { useAppStore } from '@/store/modules/app'
import { ThemeSwitch } from '@/layout/components/ThemeSwitch'
import { LocaleDropdown } from '@/layout/components/LocaleDropdown'

import {
  LoginForm,
  MobileForm,
  QrCodeForm,
  RegisterForm,
  SSOLoginVue,
  ForgetPasswordForm
} from './components'
import { LoginStateEnum, useLoginState } from './components/useLogin'

defineOptions({ name: 'Login' })

// 登录状态为模块级共享：每次进入登录页先回到账号登录，避免登出后仍停留在上次的注册、找回密码等表单。
// SSO 授权页由 SSOLogin 子组件在其后切换为 SSO 状态
useLoginState().setLoginState(LoginStateEnum.LOGIN)

const { t } = useI18n()
const appStore = useAppStore()
const { getPrefixCls } = useDesign()
const prefixCls = getPrefixCls('login')
</script>

<style lang="scss" scoped>
$prefix-cls: #{$namespace}-login;

.#{$prefix-cls} {
  --login-ink: #11182a;
  --login-muted: #68728a;
  --login-panel: #f4f7fc;
  --login-card: #fff;
  --login-line: #e7ebf3;
  --login-cyan: #19c6df;
  --login-blue: #347edf;
  --login-pink: #df2aa7;
  --login-tool-color: #34405a;

  position: relative;
  display: grid;
  width: 100%;
  height: 100%;

  // 页面自身纵向滚动：长表单（注册、找回密码等）在桌面、窄高窗口与手机上都能完整显示
  overflow: hidden auto;
  color: var(--login-ink);
  background: var(--login-panel);
  isolation: isolate;
  grid-template-columns: minmax(0, 56%) minmax(420px, 44%);

  // 左侧深色斜切面板与网格纹理固定在视口，表单区滚动时背景不移位
  &::before {
    position: fixed;
    z-index: -3;
    width: 61%;
    background:
      radial-gradient(circle at 21% 18%, rgb(25 198 223 / 20%), transparent 28%),
      radial-gradient(circle at 72% 78%, rgb(223 42 167 / 17%), transparent 30%),
      linear-gradient(142deg, #0c1224 0%, #111a32 52%, #17213c 100%);
    content: '';
    inset: 0 auto 0 0;
    clip-path: polygon(0 0, 92% 0, 100% 100%, 0 100%);
  }

  &::after {
    position: fixed;
    z-index: -2;
    width: 58%;
    background-image:
      linear-gradient(rgb(255 255 255 / 8%) 1px, transparent 1px),
      linear-gradient(90deg, rgb(255 255 255 / 8%) 1px, transparent 1px);
    background-size: 48px 48px;
    content: '';
    opacity: 0.26;
    inset: 0 auto 0 0;
    mask-image: linear-gradient(to right, #000 30%, transparent 94%);
  }
}

.login-header {
  position: absolute;
  top: 0;
  left: 0;
  z-index: 10;
  display: flex;
  width: 100%;
  padding: 28px clamp(28px, 3.5vw, 58px);
  align-items: center;
  justify-content: space-between;
}

.brand {
  display: flex;
  min-width: 0;
  color: #fff;
  gap: 12px;
  align-items: center;
}

.brand-mark {
  display: grid;
  width: 42px;
  height: 42px;
  background: rgb(255 255 255 / 8%);
  border: 1px solid rgb(255 255 255 / 16%);
  border-radius: 13px;
  box-shadow: inset 0 1px rgb(255 255 255 / 12%);
  flex: none;
  place-items: center;
  backdrop-filter: blur(10px);

  img {
    width: 31px;
    height: 31px;
    object-fit: contain;
  }
}

.brand-name {
  max-width: 38vw;
  overflow: hidden;
  font-size: 17px;
  font-weight: 650;
  letter-spacing: 0.01em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.login-tools {
  display: flex;
  padding: 8px 11px;
  color: var(--login-tool-color);
  background: rgb(255 255 255 / 72%);
  border: 1px solid rgb(17 24 39 / 7%);
  border-radius: 999px;
  box-shadow: 0 8px 28px rgb(39 51 89 / 8%);
  gap: 12px;
  align-items: center;
  backdrop-filter: blur(14px);
}

.tool-divider {
  width: 1px;
  height: 17px;
  background: rgb(17 24 39 / 12%);
}

.login-visual {
  position: sticky;
  top: 0;
  display: flex;
  height: 100vh;
  padding: 116px clamp(48px, 7vw, 112px) 54px clamp(42px, 6vw, 96px);
  overflow: hidden;
  color: #fff;
  flex-direction: column;
  grid-column: 1;
  grid-row: 1;
  align-self: start;
  justify-content: center;
}

.visual-copy {
  position: relative;
  z-index: 2;
  max-width: 620px;

  h1 {
    max-width: 590px;
    margin: 20px 0 16px;
    font-size: clamp(38px, 4.2vw, 66px);
    font-weight: 720;
    line-height: 1.08;
    letter-spacing: -0.035em;
  }

  p {
    max-width: 520px;
    margin: 0;
    font-size: clamp(15px, 1.35vw, 18px);
    line-height: 1.75;
    color: rgb(226 234 255 / 70%);
  }
}

.visual-kicker {
  display: flex;
  font-family: SFMono-Regular, Consolas, monospace;
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.18em;
  color: rgb(218 230 255 / 72%);
  gap: 10px;
  align-items: center;

  span {
    width: 24px;
    height: 2px;
    background: linear-gradient(90deg, var(--login-cyan), var(--login-pink));
  }
}

/* ------------------------------- 施工总平面场景 ------------------------------- */

.plan-scene {
  position: relative;
  width: min(560px, 46vw);
  height: clamp(250px, 32vh, 330px);
  margin-top: clamp(34px, 5vh, 64px);
  flex: none;
}

/* 场地图纸网格：比页面底纹更密，暗示施工图纸 */
.plan-grid {
  position: absolute;
  inset: 0;
  background-image:
    linear-gradient(rgb(120 180 230 / 14%) 1px, transparent 1px),
    linear-gradient(90deg, rgb(120 180 230 / 14%) 1px, transparent 1px);
  background-size: 22px 22px;
  mask-image: linear-gradient(to right, #000 62%, transparent 100%);
  opacity: 0.7;
}

/* 左侧标高轴：一条竖线带三个刻度，是建筑图纸的语汇 */
.plan-axis {
  position: absolute;
  top: 6%;
  left: 0;
  width: 1px;
  height: 82%;
  background: linear-gradient(
    180deg,
    transparent,
    rgb(25 198 223 / 42%) 12%,
    rgb(25 198 223 / 42%) 88%,
    transparent
  );
}

.axis-mark {
  position: absolute;
  left: -5px;
  width: 11px;
  height: 1px;
  background: rgb(25 198 223 / 62%);

  &--top {
    top: 0;
  }

  &--mid {
    top: 46%;
  }

  &--base {
    bottom: 0;
  }
}

/* 每一条楼层线 = 一项真实业务 */
.plan-floor {
  position: absolute;
  left: clamp(28px, 4vw, 46px);
  display: flex;
  align-items: center;
  gap: 10px;
  width: min(430px, 36vw);
}

.plan-floor--one {
  top: 14%;
  animation: plan-rise 720ms cubic-bezier(0.2, 0.8, 0.2, 1) both;
}

.plan-floor--two {
  top: 46%;
  animation: plan-rise 720ms 120ms cubic-bezier(0.2, 0.8, 0.2, 1) both;
}

.plan-floor--three {
  top: 78%;
  animation: plan-rise 720ms 240ms cubic-bezier(0.2, 0.8, 0.2, 1) both;
}

.floor-label {
  width: 4.6em;
  font-size: 12px;
  font-weight: 550;
  letter-spacing: 0.02em;
  color: rgb(198 220 248 / 62%);
  flex: none;
}

.floor-bar {
  height: 6px;
  border-radius: 99px;
  flex: none;

  &--done {
    background: linear-gradient(90deg, rgb(25 198 223 / 78%), rgb(25 198 223 / 26%));
  }

  &--live {
    background: linear-gradient(90deg, var(--login-pink), rgb(223 42 167 / 20%));
    animation: bar-breathe 2.6s ease-in-out infinite;
  }
}

/* 塔吊：场景里唯一持续运动的元素，说明工地「正在施工」 */
.plan-crane {
  position: absolute;
  top: 2%;
  right: 4%;
  width: 96px;
  height: 100%;
  opacity: 0.9;
}

.crane-mast {
  position: absolute;
  bottom: 20%;
  left: 26%;
  width: 2px;
  height: 52%;
  background: linear-gradient(180deg, rgb(25 198 223 / 74%), rgb(25 198 223 / 16%));
}

.crane-arm {
  position: absolute;
  top: 20%;
  left: 8%;
  width: 84%;
  height: 2px;
  background: linear-gradient(90deg, var(--login-pink), rgb(25 198 223 / 70%));
  transform-origin: 26% 50%;
  animation: crane-swing 14s ease-in-out infinite;
}

.crane-cable,
.crane-hook {
  transform-origin: 26% 50%;
  animation: crane-swing 14s ease-in-out infinite;
}

.crane-cable {
  position: absolute;
  top: 22%;
  right: 12%;
  width: 1px;
  height: 34%;
  background: rgb(255 255 255 / 34%);
}

.crane-hook {
  position: absolute;
  top: 56%;
  right: 12%;
  width: 7px;
  height: 7px;
  border: 1.5px solid var(--login-pink);
  border-radius: 2px;
}

/* --------------------------------- 表单区 --------------------------------- */

// 表单区随内容增高，由页面滚动承载，不固定卡片高度
.form-stage {
  position: relative;
  display: grid;
  padding: 104px clamp(32px, 5vw, 78px) 44px;
  grid-column: 2;
  grid-row: 1;
  place-items: center;

  &::before {
    position: absolute;
    top: 14%;
    right: -15%;
    z-index: -1;
    width: 380px;
    height: 380px;
    pointer-events: none;
    background: radial-gradient(circle, rgb(52 126 223 / 9%), transparent 67%);
    border-radius: 50%;
    content: '';
  }
}

.form-card {
  position: relative;
  display: flex;
  width: min(100%, 480px);
  padding: clamp(28px, 3vw, 40px);
  background: var(--login-card);
  border: 1px solid rgb(255 255 255 / 86%);
  border-radius: 28px;
  box-shadow:
    0 30px 80px rgb(42 57 91 / 13%),
    0 2px 10px rgb(42 57 91 / 5%);
  flex-direction: column;
  align-items: stretch;

  &::before {
    position: absolute;
    top: 0;
    left: 30px;
    width: 82px;
    height: 3px;
    background: linear-gradient(90deg, var(--login-pink), var(--login-cyan));
    border-radius: 0 0 99px 99px;
    content: '';
  }
}

// 六类表单的控件外观：只在外壳内调整输入框、按钮、复选框外观与 46px 高度，
// 表单组件、校验与认证逻辑不变；禁用、校验失败状态与带后缀按钮的输入组圆角沿用 Element Plus
.form-card {
  :deep(.el-input__wrapper) {
    min-height: 46px;
  }

  :deep(.el-input:not(.el-input-group) > .el-input__wrapper) {
    border-radius: 13px;
  }

  :deep(.el-input:not(.is-disabled) > .el-input__wrapper) {
    background: color-mix(in srgb, var(--login-panel) 72%, var(--login-card));
    box-shadow: inset 0 0 0 1px var(--login-line);
    transition:
      box-shadow 180ms ease,
      transform 180ms ease,
      background-color 180ms ease;
  }

  :deep(.el-input:not(.is-disabled) > .el-input__wrapper:hover) {
    box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--login-blue) 42%, var(--login-line));
  }

  :deep(.el-input:not(.is-disabled) > .el-input__wrapper.is-focus) {
    background: var(--login-card);
    transform: translateY(-1px);
    box-shadow:
      inset 0 0 0 1.5px var(--login-blue),
      0 7px 20px rgb(52 126 223 / 10%);
  }

  :deep(.el-form-item.is-error .el-input > .el-input__wrapper) {
    box-shadow: inset 0 0 0 1px var(--el-color-danger);
  }

  :deep(.el-input__inner) {
    color: var(--login-ink);
  }

  :deep(.el-checkbox__label) {
    color: var(--login-muted);
  }

  :deep(.el-button:not(.is-link, .is-text)) {
    min-height: 46px;
    border-radius: 13px;
  }

  :deep(.el-button--primary:not(.is-link, .is-text, .is-plain)) {
    font-weight: 650;
    border: 0;
    box-shadow: 0 13px 28px color-mix(in srgb, var(--el-color-primary) 25%, transparent);
    transition:
      transform 180ms ease,
      box-shadow 180ms ease;
  }

  :deep(.el-button--primary:not(.is-link, .is-text, .is-plain, .is-disabled):hover) {
    transform: translateY(-2px);
    box-shadow: 0 16px 34px color-mix(in srgb, var(--el-color-primary) 32%, transparent);
  }
}

.ambient {
  position: fixed;
  z-index: -1;
  pointer-events: none;
  border-radius: 50%;
  filter: blur(1px);

  &--cyan {
    top: -110px;
    left: 42%;
    width: 280px;
    height: 280px;
    background: rgb(25 198 223 / 8%);
  }

  &--pink {
    right: -100px;
    bottom: -120px;
    width: 300px;
    height: 300px;
    background: rgb(223 42 167 / 7%);
  }
}

@keyframes plan-rise {
  from {
    opacity: 0;
    transform: translateX(-14px);
  }

  to {
    opacity: 1;
    transform: translateX(0);
  }
}

@keyframes bar-breathe {
  0%,
  100% {
    opacity: 0.85;
  }

  50% {
    opacity: 0.4;
  }
}

@keyframes crane-swing {
  0%,
  100% {
    transform: rotate(-3deg);
  }

  50% {
    transform: rotate(4deg);
  }
}

.#{$prefix-cls}.is-dark {
  --login-ink: #eef3ff;
  --login-muted: #9da9c1;
  --login-panel: #0d1425;
  --login-card: #151e31;
  --login-line: #27324a;
  --login-tool-color: #dce6fb;

  .login-tools {
    background: rgb(21 30 49 / 76%);
    border-color: rgb(255 255 255 / 9%);
  }

  .tool-divider {
    background: rgb(255 255 255 / 13%);
  }

  .form-card {
    border-color: rgb(255 255 255 / 7%);
    box-shadow: 0 30px 80px rgb(0 0 0 / 24%);
  }
}

// 窄高窗口：装饰场景让位，欢迎语仍可见
@media (height <= 720px) and (width > 860px) {
  .plan-scene {
    display: none;
  }
}

@media (width <= 1080px) {
  .#{$prefix-cls} {
    grid-template-columns: minmax(0, 51%) minmax(420px, 49%);

    &::before {
      width: 57%;
    }
  }

  .plan-scene {
    width: 44vw;
  }

  .plan-floor {
    width: min(360px, 34vw);
  }

  .login-visual {
    padding-right: 54px;
    padding-left: 46px;
  }
}

@media (width <= 860px) {
  .#{$prefix-cls} {
    --login-tool-color: #e8efff;

    display: block;
    background:
      radial-gradient(circle at 12% 8%, rgb(25 198 223 / 18%), transparent 28%),
      radial-gradient(circle at 90% 88%, rgb(223 42 167 / 14%), transparent 30%), #0e1629;

    &::before {
      display: none;
    }

    &::after {
      width: 100%;
      opacity: 0.14;
      mask-image: linear-gradient(to bottom, #000, transparent 72%);
    }
  }

  .login-header {
    padding: 22px 24px;
  }

  .login-tools {
    background: rgb(10 18 35 / 54%);
    border-color: rgb(255 255 255 / 12%);
  }

  .tool-divider {
    background: rgb(255 255 255 / 14%);
  }

  .login-visual {
    display: none;
  }

  .ambient,
  .form-stage::before {
    display: none;
  }

  .form-stage {
    min-height: 100%;
    padding: 96px 22px 28px;
  }

  .form-card {
    animation: mobile-card-in 480ms cubic-bezier(0.2, 0.8, 0.2, 1) both;
  }
}

@media (width <= 520px) {
  .login-header {
    padding: max(16px, env(safe-area-inset-top)) 16px 12px;
  }

  .brand {
    gap: 9px;
  }

  .brand-mark {
    width: 36px;
    height: 36px;
    border-radius: 11px;

    img {
      width: 27px;
      height: 27px;
    }
  }

  .brand-name {
    max-width: 43vw;
    font-size: 14px;
  }

  .login-tools {
    padding: 6px 8px;
    gap: 8px;
  }

  .form-stage {
    padding: 82px 14px max(18px, env(safe-area-inset-bottom));
    align-items: start;
  }

  .form-card {
    padding: 30px 22px 26px;
    border-radius: 24px;
  }
}

@keyframes mobile-card-in {
  from {
    opacity: 0;
    transform: translateY(14px) scale(0.985);
  }

  to {
    opacity: 1;
    transform: translateY(0) scale(1);
  }
}

@media (prefers-reduced-motion: reduce) {
  .plan-floor,
  .floor-bar--live,
  .crane-arm,
  .crane-cable,
  .crane-hook,
  .form-card {
    animation: none !important;
  }

  .form-card :deep(.el-input__wrapper),
  .form-card :deep(.el-button) {
    transition: none !important;
  }
}
</style>

<style lang="scss">
// 暗色下表单内分隔线文字与卡片的底色跟随登录卡片色
.dark .login-form {
  .el-divider__text {
    background-color: var(--login-card, var(--login-bg-color));
  }

  .el-card {
    background-color: var(--login-card, var(--login-bg-color));
  }
}
</style>

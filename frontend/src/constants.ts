import packageJson from '../package.json'

/** 前端版本唯一来源：package.json，避免多处手写导致不一致。 */
export const APP_VERSION: string = packageJson.version
export const APP_NAME_ZH = '载数方舟'
export const APP_NAME_EN = 'DataArk'

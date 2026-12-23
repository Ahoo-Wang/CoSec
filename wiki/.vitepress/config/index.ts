/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { copyFileSync, cpSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { defineConfig } from 'vitepress'
import { MermaidMarkdown } from 'vitepress-plugin-mermaid'
import { en } from './en'
import { zh } from './zh'

export default defineConfig({
  title: 'CoSec',
  description: en.description,
  // Fail the build on broken internal links.
  ignoreDeadLinks: false,
  // AGENTS.md, and CLAUDE.md which imports it, are for contributors, not pages of the site.
  srcExclude: ['AGENTS.md', 'CLAUDE.md'],
  sitemap: {
    hostname: 'https://cosec.ahoo.me',
  },
  // llms.txt stays at the repository root, where the READMEs and agents look for it; the site serves that file, not a
  // second copy to keep in sync. `check:docs` holds its links to the pages.
  // schema/ stays at the repository root as well: its files are generated there (`:document:generateSchemas`) and their
  // `$id` is https://cosec.ahoo.me/schema/<line>/<file>, the path under which the site serves them. Every line's
  // directory is copied, so a released line keeps its URL after `main` moves on. `check:docs` holds links to them.
  buildEnd(siteConfig) {
    const root = resolve(siteConfig.srcDir, '..')
    copyFileSync(resolve(root, 'llms.txt'), join(siteConfig.outDir, 'llms.txt'))
    cpSync(resolve(root, 'schema'), join(siteConfig.outDir, 'schema'), { recursive: true })
  },
  head: [
    ['link', { rel: 'icon', type: 'image/svg+xml', href: '/logo.svg' }],
    ['script', { async: '', src: 'https://www.googletagmanager.com/gtag/js?id=G-7BDR21FTDV' }],
    ['script', {}, "window.dataLayer = window.dataLayer || [];\nfunction gtag(){dataLayer.push(arguments);}\ngtag('js', new Date());\ngtag('config', 'G-7BDR21FTDV');"],
  ],
  themeConfig: {
    search: {
      provider: 'local',
      options: {
        detailedView: true,
      },
    },
  },
  locales: {
    root: {
      ...en,
    },
    zh: {
      ...zh,
      themeConfig: {
        ...zh.themeConfig,
        search: {
          provider: 'local',
          options: {
            detailedView: true,
            translations: {
              button: {
                buttonText: '搜索',
                buttonAriaLabel: '搜索文档',
              },
              modal: {
                displayDetails: '显示详情',
                resetButtonTitle: '清除搜索',
                backButtonTitle: '返回',
                noResultsText: '未找到相关结果',
                footer: {
                  selectText: '选择',
                  navigateText: '切换',
                  closeText: '关闭',
                },
              },
            },
          },
        },
      },
    },
  },
  markdown: {
    theme: {
      light: 'github-light',
      dark: 'github-dark',
    },
    config(md) {
      // Turns ```mermaid blocks into <Mermaid>, which theme/Mermaid.vue renders.
      md.use(MermaidMarkdown)
    },
  },
  vite: {
    optimizeDeps: {
      include: ['mermaid'],
    },
  },
})
